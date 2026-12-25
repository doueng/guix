;; Utkik's decision inbox in Tern: every source's threads (varv, agy, local
;; and any later connector) with their open decision cards, the selected
;; thread over the thread list, under Kaj a pane of its own (tern.pair) as in
;; varv's Inbox (gv: every thread in one outline). It talks
;; only to `utkik serve`'s loopback EDN socket (tern.utkik.client) and never
;; loads varv's code; tern.utkik.view holds the pure parts. On a varv thread
;; RET and J reach into tern.mod.varv when it is loaded.
(ns tern.mod.utkik
  (:require [clojure.string :as str]
            [tern.api :as t :refer [defcommand]]
            [tern.control :as control]
            [tern.doc :as doc]
            [tern.pair :as pair]
            [tern.utkik.agy :as agy]
            [tern.utkik.client :as client]
            [tern.utkik.view :as v]))

(declare refresh! redraw! select! here draw-list! draw-thread! other-pane! compose! open-thread! close-transcript! draw-transcript-head!)

;;; Talking to utkik.

(defn call!
  "COMMAND with ARGS to utkik serve: its :ok value, or a thrown refusal."
  [command args]
  (client/request! command args))

(defn async!
  "F on another fiber, then (DONE result) on the main loop; a failure is a
  message, after (FAILED e) when given."
  ([f] (async! f (fn [_])))
  ([f done] (async! f done nil))
  ([f done failed]
   (future
     (try (let [r (f)] (t/post! #(done r)))
          (catch Throwable e
            (t/post! #(do (when failed (failed e))
                          (t/error-message (str "utkik: " (or (ex-message e) e))))))))))

(defn act!
  "COMMAND with ARGS, then MSG (a string or a fn of the result) and a
  reload. PENDING shows at once, until utkik answers."
  [command args & [msg pending]]
  (when pending (t/message pending))
  (async! #(call! command args)
          (fn [r] (when msg (t/message (if (fn? msg) (msg r) msg))) (refresh!))))

;;; Buffers.

(def list-buf "*utkik threads*")
(def thread-buf "*utkik thread*")
(def outline-buf "*utkik inbox*")
(def compose-buf "*utkik write*")
(def transcript-buf "*utkik transcript*")
(def help-buf "*utkik help*")

(def glass-style "nostatus noeob glass noecho")

(defn handle-of [name] (:handle (some #(when (= name (:name %)) %) (tern.core/buffers))))

(defn window-of [name]
  (when-let [h (handle-of name)] (some #(when (= h (:buffer %)) %) (tern.core/windows))))

(defn current? [name] (= name (:name (t/buffer))))

(defn in-window [w f]
  (let [back (tern.core/window)]
    (tern.core/select-window! (:index w) :raw)
    (try (f) (finally (tern.core/select-window! back :raw)))))

(defn glass! [& {:keys [cursor]}]
  (t/ex! (str "setlocal " glass-style (if cursor " cursor nocursorline" " nocursor cursorline"))))

(defn- buf-text [name]
  (cond (current? name) (tern.core/text 0 (tern.core/buf-len))
        (window-of name) (in-window (window-of name) #(tern.core/text 0 (tern.core/buf-len)))))

(defn show!
  "Buffer NAME with TEXT, read-only Org in glass-style: redrawn in place when
  it exists, else made in this window; with :wrap it soft-wraps. DOC is
  its blocks (tern.doc), set even when the text stays: a list row's line
  cuts a title its block has whole."
  [name text & {:keys [wrap doc]}]
  (if-let [h (handle-of name)]
    (when (not= text (buf-text name)) (tern.core/set-text! h text))
    (do (tern.core/scratch! name text)
        (tern.core/readonly! true)
        (tern.core/set-lang! "org")
        (when wrap (t/wrap! true :local))
        (glass!)))
  (tern.core/set-doc! (handle-of name) doc)
  (handle-of name))

(defn display! [name] (tern.core/show-buffer! (handle-of name)))

(defn cursor-line [name]
  (if (current? name)
    (first (tern.core/line-col))
    (if-let [w (window-of name)] (in-window w #(first (tern.core/line-col))) 0)))

(defn goto-line! [name l]
  (let [f #(tern.core/set-cursor! (tern.core/pos l 0))]
    (if (or (current? name) (nil? (window-of name))) (f) (in-window (window-of name) f))))

;;; State.

(defonce config
  ;; :list-rows, the thread list's height under the selected thread. :panes,
  ;; whether the list shows in a Kaj pane of its own under the thread
  ;; (tern.pair), as varv's Inbox does: what (panes! ...) said, else nil and
  ;; TERN_UTKIK_PANES decides (panes?). Never read the environment here: this
  ;; form runs when Tern's heap image is built, not when Tern starts.
  (atom {:list-rows 10 :panes nil}))

(defn panes?
  "Whether the thread list shows in a Kaj pane of its own: as (panes! ...)
  said, else unless TERN_UTKIK_PANES=0."
  []
  (if-some [on (:panes @config)] on (not= "0" (System/getenv "TERN_UTKIK_PANES"))))

(defonce inbox
  (atom {:view :split        ; or :outline (gv)
         :folds nil
         :seen-keys #{}
         :selected nil
         :show-archived false
         :filter nil          ; nil (all) or a source keyword (f)
         :query nil           ; what the threads shown hold (F)
         :hits nil            ; {:query :threads}: agy's full-text hits for :query
         :limits nil          ; {group n}: threads RET asked the outline for
         :data nil            ; utkik's :sections read
         :whole? false        ; whether :data's rows are whole threads
         :full {}             ; {id thread}: :thread reads, none older than :data
         :loaded? false}))

(defn- hits-of [{:keys [query hits]}]
  (when (and query (= query (:query hits))) (:threads hits)))

(defn shown-data
  "utkik's sections, and the agy conversations only the search found, under
  the source filter and the search."
  ([] (shown-data @inbox))
  ([st]
   (let [hits (hits-of st)]
     (v/filter-text (v/filter-source (v/with-hits (:data st) hits) (:filter st)) (:query st) hits))))

(defn- now-ms [] (System/currentTimeMillis))

(defn text-cols []
  (max 20 (min 86 (dec (or (some #(some-> (window-of %) :w) [thread-buf outline-buf transcript-buf]) 81)))))

(defn thread-of
  "Thread ID as best known: its :thread read, else its list row. The read
  wins: a row leaves out what the owner approves by (its cards' :details and
  :evidence), and :full never holds a read older than the row."
  ([id] (thread-of @inbox id))
  ([st id]
   (let [row (some #(when (= id (:id %)) %) (v/rows (v/with-hits (:data st) (hits-of st))))]
     (if-let [f (get-in st [:full id])]
       (merge f (select-keys row [:bucket]))
       row))))

;;; Drawing.

(defn- with-default-folds-for [st lines]
  (let [keys (set (map :key (v/outline lines)))
        new (remove (:seen-keys st) keys)]
    (if (seq new)
      (let [defaults (v/default-folds lines (= :split (:view st)))]
        (-> st
            (update :folds #(into (or % #{}) (filter defaults new)))
            (update :seen-keys into new)))
      st)))

(defn- place [lines src l]
  (when-let [i (get src l)]
    (let [h (last (filter #(<= (:line %) i) (v/outline lines)))]
      {:key (:key h) :off (- i (:line h 0))})))

(defn- land [lines src {:keys [key off]}]
  (if-let [h (some #(when (= key (:key %)) %) (v/outline lines))]
    (let [target (+ (:line h) off)]
      (or (some (fn [[vl s]] (when (>= s target) vl)) (map-indexed vector src)) (max 0 (dec (count src)))))
    0))

(defn thread-lines [st id]
  (if-let [th (and id (thread-of st id))]
    (v/thread-lines th {:now (now-ms) :cols (text-cols)})
    [(cond (not (:loaded? st)) "Loading…" id (str "* GONE " id) :else "No threads")]))

(defn draw-thread! []
  (let [{:keys [selected] :as st} @inbox
        tl (thread-lines st selected)
        st (swap! inbox with-default-folds-for tl)
        {vl :lines src :src} (v/fold-view tl (:folds st))
        before (when (= selected (:thread-shown st)) (place (:thread-lines st) (:thread-src st) (cursor-line thread-buf)))]
    (swap! inbox assoc :thread-lines tl :thread-src src :thread-view vl :thread-shown selected)
    (when (or (window-of thread-buf) (current? thread-buf))
      (show! thread-buf (str/join "\n" vl) :wrap true :doc (doc/org-blocks vl))
      (goto-line! thread-buf (if before (land tl src before) (or (v/first-card-line vl) 0))))))

(defn draw-list! []
  (let [{:keys [selected show-archived loaded? policy] :as st} @inbox
        w (or (some-> (window-of list-buf) :w) 60)
        {:keys [lines ids] rows :doc} (if loaded?
                                       (v/list-lines (shown-data st) (max 30 (- w 2)) (now-ms) show-archived policy)
                                       {:lines ["Loading…"] :ids [nil]})]
    (swap! inbox assoc :list-ids (vec ids))
    (show! list-buf (str/join "\n" lines) :doc (when rows (doc/list-blocks rows)))
    (when-let [i (and selected (some (fn [[i id]] (when (= id selected) i)) (map-indexed vector ids)))]
      (when (not= i (cursor-line list-buf)) (goto-line! list-buf i)))))

(defn draw-outline! []
  (let [{:keys [loaded? show-archived limits query selected] :as st} @inbox
        groups (v/outline-groups (shown-data st) {:limits limits :show-archived show-archived :all? (some? query) :pin selected})
        lines (let [ls (v/outline-lines groups {:now (now-ms) :cols (text-cols) :limits limits})]
                (cond (seq ls) ls loaded? ["No threads"] :else ["Loading…"]))
        st (swap! inbox with-default-folds-for lines)
        {vl :lines src :src} (v/fold-view lines (:folds st))
        before (when (:outline-src st) (place (:outline-lines st) (:outline-src st) (cursor-line outline-buf)))]
    (swap! inbox assoc :outline-lines lines :outline-src src :outline-view vl
           :outline-groups groups :outline-ids (v/key-index (mapcat :threads groups)))
    (show! outline-buf (str/join "\n" vl) :wrap true :doc (doc/org-blocks vl))
    (when before (goto-line! outline-buf (land lines src before)))))

(defn badge! []
  (let [n (get-in @inbox [:data :badge] 0)
        {f :filter q :query} @inbox
        mode (some-> (get-in @inbox [:policy :accept-mode]) name)]
    (tern.core/status! (str (if (pos? n) (str "utkik ● " n) "")
                            (when mode (str " [" mode "]"))
                            (when f (str " [" (name f) "]"))
                            (when q (str " /" q))))))

(defonce listener (atom nil))

(defn redraw! []
  ;; A read that was under way when q closed the inbox must not bring its badge back.
  (when @listener (badge!))
  (when (or (window-of outline-buf) (current? outline-buf)) (draw-outline!))
  (when (or (window-of list-buf) (current? list-buf)) (draw-list!))
  (when (or (window-of thread-buf) (current? thread-buf)) (draw-thread!))
  (draw-transcript-head!))

;;; Work that would move windows or redraw under the composer while the
;;; person types in it waits until they are out of it.

(defonce ^:private deferred (atom (sorted-map)))

(defn- composing? [] (current? compose-buf))

(defn- when-free!
  "F now, or once the composer is no longer current; a later F for the same
  K replaces one that waits."
  [k f]
  (if (composing?)
    (swap! deferred assoc k f)
    (do (swap! deferred dissoc k) (f)))
  nil)

(defn- run-deferred!
  "What when-free! kept, posted: a hook or timer gets 50 to 200 ms and a
  redraw of a thousand threads can take longer."
  []
  (when (and (seq @deferred) (not (composing?)))
    (let [kfs @deferred]
      (reset! deferred (sorted-map))
      (doseq [[k f] kfs] (t/post! #(when-free! k f))))))

;;; Loading.

(defonce ^:private refreshing (atom :idle))

(defn- fetch-full [id] (when id (try (call! :thread {:id id}) (catch clojure.lang.ExceptionInfo _ nil))))

(defn- read-whole!
  "Read again when the outline shows but the rows are the list's slim ones."
  []
  (let [{:keys [view whole?]} @inbox]
    (when (and (= :outline view) (not whole?)) (refresh!))))

(defn- apply-read!
  "What refresh! read, with SEL0 selected when it asked, drawn."
  [sel0 {:keys [data whole? policy full]}]
  (swap! inbox (fn [st]
                 (let [before (v/shown-ids (shown-data st) (:show-archived st))
                       st' (cond-> (assoc st :data data :whole? whole? :loaded? true
                                    ;; The other reads may be older than DATA now.
                                    :full (if (and sel0 full) {sel0 full} {}))
                             policy (assoc :policy policy))
                       d' (shown-data st')
                       now (v/shown-ids d' (:show-archived st'))
                       sel (or (some #{(:goto st)} now)
                               (v/choose (:selected st) before now (set (v/waiting-ids d'))))]
                   (cond-> (assoc st' :selected sel)
                     (some #{(:goto st)} now) (dissoc :goto)))))
  (redraw!)
  (let [{:keys [selected full]} @inbox]
    (when (and selected (not= selected sel0) (not (contains? full selected))) (select! selected)))
  ;; gv may have come while a read for the split view was under way.
  (read-whole!))

(defn refresh!
  "Read the sections and the selected thread from utkik, then redraw. The
  outline shows every thread whole, so it asks for whole threads; the list's
  rows lack the card details and the last message. One read at a time: asks
  while one runs make one more after it."
  []
  (if (not= :idle @refreshing)
    (reset! refreshing :again)
    (do (reset! refreshing :running)
        (let [{sel0 :selected view :view} @inbox
              whole? (= :outline view)]
          (async! #(let [data (call! :sections {:include-archived true :full whole?})
                         pol (try (call! :policy {}) (catch Throwable _ nil))]
                     {:data data :whole? whole? :policy pol :full (fetch-full sel0)})
                  (fn [r]
                    (let [again (= :again @refreshing)]
                      (reset! refreshing :idle)
                      (when-free! :read #(apply-read! sel0 r))
                      (when again (refresh!))))
                  (fn [_] (reset! refreshing :idle)))))))

(defonce ^:private loader (atom {:running false :wanted nil}))

(defn- run-loader! []
  (when-let [id (let [{:keys [running wanted]} @loader]
                  (when (and (not running) wanted) (swap! loader assoc :running true :wanted nil) wanted))]
    (let [data (:data @inbox)]
      (async! #(fetch-full id)
              (fn [full]
                (swap! loader assoc :running false)
                (let [st @inbox]
                  (cond (identical? data (:data st)) (when full (swap! inbox assoc-in [:full id] full))
                        ;; A reload came in between, so this read may be older than its rows.
                        (and (= id (:selected st)) (not (contains? (:full st) id))) (swap! loader update :wanted #(or % id))))
                (when (= id (:selected @inbox)) (when-free! :thread draw-thread!))
                (run-loader!))
              (fn [_] (swap! loader assoc :running false) (run-loader!))))))

(defn select!
  "Thread ID becomes the selected one: the list's cursor goes to it and the
  thread pane shows it at once, then its full read loads (latest wins).
  Another thread's transcript gives that pane back."
  [id]
  (when (not= id (:thread (:transcript @inbox))) (close-transcript!))
  (swap! inbox assoc :selected id)
  (when-let [i (some (fn [[i x]] (when (= x id) i)) (map-indexed vector (:list-ids @inbox)))]
    (when (not= i (cursor-line list-buf)) (goto-line! list-buf i)))
  (draw-thread!)
  (when id (swap! loader assoc :wanted id) (run-loader!)))

;;; Push: utkik POSTs "changed" to each registered port after a commit.

(defn listen!
  "Listen on a loopback port and register it with utkik (:register-view!),
  so its commits reload the inbox without polling."
  []
  (when-not @listener
    (let [server (java.net.ServerSocket. 0 50 (java.net.InetAddress/getByName "127.0.0.1"))
          port (.getLocalPort server)]
      (reset! listener server)
      (async! #(call! :register-view! {:port port}))
      (future
        (loop []
          (when-let [c (try (.accept server) (catch Throwable _ nil))]
            (try (let [in (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream c) "UTF-8"))
                       head (loop [ls []] (let [l (.readLine in)] (if (or (nil? l) (= "" l)) ls (recur (conj ls l)))))
                       n (or (some #(some-> (re-find #"(?i)^content-length:\s*(\d+)" %) second parse-long) head) 0)
                       buf (char-array n)]
                   (loop [k 0] (when (< k n) (let [r (.read in buf k (- n k))] (when (pos? r) (recur (+ k r))))))
                   (let [[verb a] (str/split (str/trim (String. buf)) #"\s+")]
                     (if (= "goto" verb)
                       (t/post! #((resolve 'tern.mod.utkik/goto!) a))
                       (t/post! refresh!))))
                 (catch Throwable _ nil)
                 (finally (try (.close c) (catch Throwable _ nil))))
            (recur)))))))

(defn unlisten! []
  (when-let [s @listener]
    (try (.close s) (catch Throwable _ nil))
    (reset! listener nil)))

;;; Where the cursor is.

(defn here
  "{:thread id :card [short-id kind] :line :key :row} under the cursor."
  []
  (let [n (:name (t/buffer))
        [l _] (tern.core/line-col)
        st @inbox]
    (cond
      (= n list-buf) (let [id (get (:list-ids st) l)] {:thread (when (string? id) id) :row id})
      (= n thread-buf) (let [i (get (:thread-src st) l)
                             tl (:thread-lines st)]
                         {:thread (:selected st) :card (when i (v/card-at tl i)) :line (when i (get tl i)) :key (when i (v/key-at tl i))})
      (= n outline-buf) (let [i (get (:outline-src st) l)
                              ls (:outline-lines st)
                              ki (:outline-ids st)]
                          {:thread (when i (ki (v/thread-at ls i))) :card (when i (v/card-at ls i)) :line (when i (get ls i)) :key (when i (v/key-at ls i))})
      (= n compose-buf) (select-keys (:composing st) [:thread :card])
      (= n transcript-buf) {:thread (:thread (:transcript st))}
      :else {})))

(defn thread-here [] (or (:thread (here)) (throw (ex-info "no thread here" {}))))

(defn- card-of-kind
  "The card under the cursor when it is of KINDS, else the thread's first
  open card of KINDS: [short-id kind], or nil."
  [{:keys [thread card]} kinds]
  (if (and card (contains? kinds (second card)))
    card
    (when-let [c (some #(when (contains? kinds (keyword (name (:kind %)))) %) (v/open-cards (thread-of thread)))]
      [(str (:short-id c)) (keyword (name (:kind c)))])))

(defn follow-list!
  "In the thread list, whatever moved the cursor (j, k, gg, G, a search),
  the thread it lands on shows above."
  []
  (when (current? list-buf)
    (let [{:keys [thread]} (here)]
      (when (and thread (not= thread (:selected @inbox))) (select! thread)))))

;;; Views.

(defn- stacked []
  (let [ws (tern.core/windows)]
    (when (= 2 (count ws))
      (let [[a b] (sort-by :y ws)]
        (when (and (= (:x a) (:x b)) (= (:w a) (:w b))) [a b])))))

(defn layout-split!
  "The selected thread on top and the thread list under it, which is current."
  []
  (when-not (handle-of thread-buf) (show! thread-buf "" :wrap true))
  (when-not (handle-of list-buf) (show! list-buf ""))
  (if-let [[a b] (stacked)]
    (do (tern.core/select-window! (:index a)) (display! thread-buf)
        (tern.core/select-window! (:index b)) (display! list-buf))
    (do (t/ex! "only")
        (display! thread-buf)
        (tern.core/split-below! (:list-rows @config))
        (display! list-buf))))

(defn- lay-out! []
  (close-transcript!)
  (if (= :split (:view @inbox))
    (layout-split!)
    (do (t/ex! "only") (show! outline-buf "" :wrap true) (display! outline-buf)))
  (redraw!))

(defcommand utkik-inbox "Utkik's inbox: the selected thread over every source's threads (gv: one outline)." []
  (listen!)
  (lay-out!)
  (refresh!))

(defcommand utkik-inbox-toggle-view "Switch between the split view and the one-buffer outline (gv)." []
  (swap! inbox (fn [st] (-> st (update :view {:split :outline :outline :split}) (assoc :seen-keys #{} :folds nil :limits nil))))
  ;; What is loaded is current: utkik's push reloads it after each commit.
  (if (and (:loaded? @inbox) @listener)
    (do (lay-out!) (read-whole!))
    (t/run-command "utkik-inbox")))

(defcommand utkik-inbox-refresh "Reload the inbox now; utkik's commits reload it by themselves (gr)." [] (refresh!))

(defn- step-list! [n]
  (let [ids (:list-ids @inbox)
        [l _] (tern.core/line-col)
        nxt (loop [i (+ l n)] (cond (or (< i 0) (>= i (count ids))) l (some? (get ids i)) i :else (recur (+ i n))))
        id (get ids nxt)]
    (when (not= nxt l) (goto-line! list-buf nxt))
    (when (and (string? id) (not= id (:selected @inbox))) (select! id))))

(defcommand utkik-threads-next "Next row of the thread list (j)." [] (step-list! 1))
(defcommand utkik-threads-previous "Previous row of the thread list (k)." [] (step-list! -1))

(defn- step-waiting! [n]
  (let [st @inbox
        ws (set (v/waiting-ids (shown-data st)))
        all (v/shown-ids (shown-data st) (:show-archived st))
        cur (or (:thread (here)) (:selected st))
        i (.indexOf ^java.util.List all cur)
        order (if (pos? n) (concat (drop (inc i) all) (take (inc i) all)) (concat (reverse (take (max i 0) all)) (reverse (drop (max i 0) all))))]
    (if-let [target (some ws order)]
      (do (select! target)
          (if (not= :outline (:view st))
            ;; Drawing a buffer that does not exist makes it in this window.
            (draw-list!)
            ;; Drawn again with TARGET selected, which may sit past its group's page.
            (do (draw-outline!)
                (let [{:keys [outline-lines outline-src outline-ids]} @inbox
                      k (some (fn [[k id]] (when (= id target) k)) outline-ids)
                      h (some #(when (= k (:key %)) %) (v/outline outline-lines))]
                  (when h (goto-line! outline-buf (or (some (fn [[vl s]] (when (= s (:line h)) vl)) (map-indexed vector outline-src)) 0)))))))
      (t/message "no thread waits on a decision"))))

(defcommand utkik-next-decision "Next thread that needs a decision (n)." [] (step-waiting! 1))
(defcommand utkik-previous-decision "Previous thread that needs a decision (p)." [] (step-waiting! -1))

(defn page-window
  "The window over the list: the thread's, or its transcript's."
  []
  (or (window-of transcript-buf) (window-of thread-buf)))

(defn other-pane! []
  (let [w (if (current? list-buf) (page-window) (window-of list-buf))]
    (if w (tern.core/select-window! (:index w)) (t/message "o: only in the split view"))))

(defcommand utkik-other-pane "Move between the thread and the thread list (o; TAB in the list)." [] (other-pane!))

(defn- show-more!
  "RET or TAB on the outline's rest heading of GROUP: more of its threads."
  [group]
  (swap! inbox #(assoc % :limits (v/more-limits (:limits %) (:outline-groups %) group)))
  (draw-outline!))

(defn- rest-here
  "The group whose rest heading the cursor is on in the outline, or nil."
  []
  (when (current? outline-buf) (v/rest-group (:key (here)))))

(defcommand utkik-fold "Fold or unfold the heading here (TAB)." []
  (if-let [g (rest-here)]
    (show-more! g)
    (when-let [k (:key (here))]
      (swap! inbox update :folds #(if (contains? % k) (disj % k) (conj (or % #{}) k)))
      (redraw!))))

(defcommand utkik-fold-all "Fold every subheading, or unfold them all (S-TAB)." []
  (swap! inbox (fn [{:keys [view thread-lines outline-lines folds] :as st}]
                 (let [all (set (map :key (v/outline (or (if (= :split view) thread-lines outline-lines) []))))]
                   (assoc st :folds (if (seq folds) #{} (set (filter #(str/includes? % "/") all)))))))
  (redraw!))

(defn- select-shown!
  "After a filter: the first thread left when the selected one is hidden."
  []
  (let [ids (v/shown-ids (shown-data) (:show-archived @inbox))]
    (when-not (some #{(:selected @inbox)} ids) (select! (first ids)))))

(defcommand utkik-filter "Clear the search (F) when one is on, else show one source's threads, cycling all, varv, agy, local (f)." []
  (swap! inbox #(if (:query %) (assoc % :query nil) (update % :filter v/next-filter)))
  (t/message (str "utkik: " (if-let [f (:filter @inbox)] (str (name f) " threads") "every source")))
  (redraw!)
  (select-shown!))

(defn- search! [q]
  (let [q (not-empty (str/trim (str q)))
        agy? (contains? #{nil :agy} (:filter @inbox))]
    (swap! inbox assoc :query q :hits (when (and q agy?) {:query q :threads (agy/search (agy/summaries-db) q)})))
  (redraw!))

(defcommand utkik-search "Show the threads whose handle, title or project holds what you type, and the agy conversations whose text does, as you type; empty or f clears it (F)." []
  (let [old (:query @inbox)
        q (t/read-line* "Threads with: " (or old "") search!)]
    (search! (if (nil? q) old q))
    (select-shown!)
    (when-let [q (:query @inbox)]
      (t/message (str "utkik: " (count (v/rows (shown-data))) " threads with \"" q "\" (f clears)"
                      (when (and (:hits @inbox) (nil? (hits-of @inbox))) "; agy's full-text index cannot be read"))))))

;;; An agy thread's transcript, over the list in the thread's place.

(defn- agy? [thread] (= :agy (some-> (:source thread) keyword)))

(def ^:private first-steps
  "How many of a transcript's newest steps a view starts with."
  300)

(defn- transcript-text [{:keys [head body file]}]
  (str/join "\n" (cons head (or (seq body) [(str "  nothing yet in " file)]))))

(defn- draw-transcript!
  "The transcript drawn whole, its cursor on the line it was on, or still at
  the end."
  []
  (let [last-line #(when-let [w (window-of transcript-buf)] (in-window w (fn [] (dec (tern.core/line-count)))))
        line (cursor-line transcript-buf)
        end? (= line (last-line))]
    (show! transcript-buf (transcript-text (:transcript @inbox)) :wrap true)
    (when line (goto-line! transcript-buf (if end? (last-line) line)))))

(defn- transcript-head [id] (some-> (thread-of id) (v/title-line (now-ms))))

(defn draw-transcript-head!
  "The transcript's first line, which names the thread and its status, as
  utkik has them now."
  []
  (when-let [{:keys [thread head]} (:transcript @inbox)]
    (when-let [now (transcript-head thread)]
      (when (and (not= now head) (handle-of transcript-buf))
        (swap! inbox assoc-in [:transcript :head] now)
        (draw-transcript!)))))

(defn tail-transcript!
  "Appends the steps agy wrote since the last look."
  []
  (when-let [{:keys [file offset body cols]} (:transcript @inbox)]
    (if-let [h (handle-of transcript-buf)]
      (let [{:keys [steps reset] offset' :offset} (agy/read-steps file offset)
            lines (vec (mapcat #(agy/step-lines % cols) steps))]
        (swap! inbox update :transcript #(-> % (assoc :offset offset') (update :body (if reset (fn [_] lines) (fn [b] (into b lines))))))
        (cond (or reset (and (empty? body) (seq lines))) (draw-transcript!)
              (seq lines) (tern.core/append! h (str "\n" (str/join "\n" lines)))))
      (swap! inbox dissoc :transcript))))

(defn close-transcript!
  "Gives the transcript's window back to the view it covered."
  []
  (when-let [{:keys [back]} (:transcript @inbox)]
    (swap! inbox dissoc :transcript)
    (when-let [h (handle-of transcript-buf)]
      (when-let [w (and (handle-of back) (window-of transcript-buf))] (in-window w #(display! back)))
      (tern.core/kill-buffer! h))))

(defn open-transcript!
  "Agy THREAD's transcript in place of the thread view, following it as it
  grows."
  [{:keys [id external-id]}]
  (close-transcript!)
  (let [from (:name (t/buffer))
        _ (when-let [w (and (current? list-buf) (window-of thread-buf))] (tern.core/select-window! (:index w)))
        file (agy/transcript-file (agy/brain-dir) external-id)
        {:keys [steps offset]} (agy/read-steps file nil)
        cols (text-cols)]
    (swap! inbox assoc :transcript {:thread id :from from :back (:name (t/buffer)) :file file :offset offset :cols cols :head (transcript-head id)
                                    :body (vec (mapcat #(agy/step-lines % cols) (take-last first-steps steps)))})
    (show! transcript-buf (transcript-text (:transcript @inbox)) :wrap true)
    ;; append! keeps a window at the end there, so it follows what comes.
    (tern.core/set-cursor! (tern.core/buf-len))
    (t/every! ::transcript 500 tail-transcript!)))

(defcommand utkik-transcript "The agy thread's transcript, followed as it grows; q closes it (T)." []
  (let [th (thread-of (thread-here))]
    (if (agy? th) (open-transcript! th) (t/message "T: only on an agy thread"))))

(defcommand utkik-transcript-quit "Back from the transcript to where T was pressed (q)." []
  (let [{:keys [from]} (:transcript @inbox)]
    (close-transcript!)
    (when-let [w (window-of from)] (tern.core/select-window! (:index w)))
    (redraw!)))

;;; Decisions.

(defn- pick-card-here [{:keys [thread card]}]
  (when thread (v/pick-card (thread-of thread) card)))

(defn pick! [n]
  (let [h (here)]
    (if-let [sid (pick-card-here h)]
      (act! :pick! {:thread (:thread h) :card sid :option n} (str "picked " n " on " sid " (s sends)") (str "picking " n " on " sid "…"))
      (t/message "no card to pick on here"))))

(doseq [n (range 1 10)]
  (t/command! (str "utkik-pick-" n) (str "Pick option " n " of the card here.") #(pick! n) :module "tern.mod.utkik"))

(defcommand utkik-pick-recommended "Pick the recommended option of the card here (.)." []
  (let [h (here)
        sid (pick-card-here h)
        c (when sid (v/card-by-id (thread-of (:thread h)) sid))]
    (if (and c (v/recommended-index c))
      (act! :pick! {:thread (:thread h) :card sid :option :recommended} (str "picked the recommended option of " sid " (s sends)") (str "picking the recommended option of " sid "…"))
      (t/message "nothing recommended here"))))

(defcommand utkik-answer "Answer the card here in your own words, or write a note; C-n sends, C-c C-c keeps it as a draft (i)." []
  (let [h (here)]
    (when-let [thread (:thread h)]
      (let [[sid] (card-of-kind h #{:choice :approval :draft})
            th (thread-of thread)
            c (when sid (v/card-by-id th sid))]
        (if (:unlisted th)
          (t/message "utkik does not have this conversation, so it cannot take a note; RET opens it in agy")
          (compose! (if sid
                     {:kind :answer :thread thread :card sid :text (get-in c [:draft :text])}
                     {:kind :note :thread thread :text (get-in th [:draft :text])})))))))

(defcommand utkik-send "Send the thread's picked or typed answer (s)." []
  (let [h (here)
        thread (thread-here)
        [sid] (:card h)]
    (act! :send! (cond-> {:thread thread} sid (assoc :card sid)) (str "sent " thread) (str "sending " thread "…"))))

(defcommand utkik-approve "Approve the approval card here (A)." []
  (let [h (here)]
    (if-let [[sid] (and (:thread h) (card-of-kind h #{:approval}))]
      (act! :approve! {:thread (:thread h) :card sid} (str "approved " sid) (str "approving " sid "…"))
      (t/message "no approval card here"))))

(defn- triage-card [h] (when (:thread h) (card-of-kind h #{:triage})))

(defn- on-triage? [h] (= :triage (second (:card h))))

(defn- leave!
  "Archives or cancels (WANT) the thread here as v/way-out has it, after its question if any."
  [want]
  (let [thread (thread-here)
        {:keys [command args ask said]} (v/way-out (or (thread-of thread) {:id thread}) want)]
    (when (or (nil? ask) (t/yes? ask))
      (act! command args said))))

(defcommand utkik-accept "Accept the triage card here, else archive the thread (a)." []
  (let [h (here)]
    (if (on-triage? h)
      (act! :triage! {:thread (:thread h) :card (first (:card h)) :decision :accept} "accepted")
      (leave! :archive))))

(defn- ask-until [prompt]
  (when-let [w (t/select prompt ["tomorrow" "next week" "a date…"])]
    (if (= "a date…" w) (some-> (t/read-line* "Until (YYYY-MM-DD): ") str/trim not-empty) w)))

(defcommand utkik-defer "Defer the triage card here, else snooze the thread, until tomorrow, next week or a date (d)." []
  (let [h (here)]
    (if (on-triage? h)
      (when-let [w (ask-until (str "Defer " (first (:card h)) " until: "))]
        (act! :triage! {:thread (:thread h) :card (first (:card h)) :decision :defer :until w} (str "deferred until " w)))
      (let [thread (thread-here)]
        (when-let [w (ask-until (str "Snooze " thread " until: "))]
          (act! :snooze! {:thread thread :until w}
                (fn [{n :open}]
                  (if (pos? (or n 0))
                    (str thread " still needs you: answer or dismiss its " (v/decisions n))
                    (str "snoozed until " w)))))))))

(defcommand utkik-cancel "Dismiss the triage card here, else cancel the thread's work after asking, or archive it when nothing runs (x)." []
  (let [h (here)]
    (if (on-triage? h)
      (act! :triage! {:thread (:thread h) :card (first (:card h)) :decision :dismiss} "dismissed")
      (leave! :cancel))))

(defcommand utkik-dismiss "Dismiss the card here, or the thread's only open card, after asking (D)." []
  (let [h (here)
        thread (thread-here)
        sid (or (first (:card h)) (let [cs (v/open-cards (thread-of thread))] (when (= 1 (count cs)) (str (:short-id (first cs))))))]
    (if-not sid
      (t/message "D: put the cursor on the card to dismiss")
      (when (t/yes? (str "Dismiss " thread " card " sid "?"))
        (act! :dismiss! {:thread thread :card sid} (str "dismissed " sid))))))

(defn- ask-dir
  "The directory a new agy thread starts in, or nil when cancelled."
  []
  (let [home (System/getProperty "user.home")
        other "another directory…"
        w (t/select "Start agy in: " (conj (v/agy-dirs (:data @inbox) (System/getProperty "user.dir")) other))]
    (if (= other w)
      (some-> (t/read-line* "Directory: " (str home "/")) str/trim not-empty (str/replace-first #"^~(?=/|$)" home))
      w)))

(defn- ask-agy-model
  "The model for a new agy thread: {:model id-or-nil}, or nil when cancelled."
  []
  (let [other "other…"
        choices (conj (into (mapv first v/agy-models) ["default"]) other)]
    (when-let [w (t/select "Model: " choices)]
      (if (= other w)
        (when-let [m (some-> (t/read-line* "Model id or label: ") str/trim not-empty)]
          {:model m})
        {:model (v/agy-model-id w)}))))

(defn- ask-agy-effort
  "The effort (thought_level) for a new agy thread: {:effort level-or-nil},
  or nil when cancelled."
  []
  (when-let [w (t/select "Effort: " (conj v/agy-efforts "default"))]
    {:effort (when-not (= "default" w) w)}))

(defcommand utkik-new-thread "Start a new thread: local, or agy in a directory with model, effort and optional first prompt (c)." []
  (when-let [source (some-> (t/select "New thread: " ["local" "agy"]) keyword)]
    (when-let [cwd (if (= :agy source) (ask-dir) "")]
      (when-let [{:keys [model]} (if (= :agy source) (ask-agy-model) {})]
        (when-let [{:keys [effort]} (if (= :agy source) (ask-agy-effort) {})]
          (when-let [title (some-> (t/read-line* (str "New " (name source) " thread: ")) str/trim not-empty)]
            ;; Esc drops the thread; a blank prompt starts the session idle.
            (when-let [body (if (= :agy source) (some-> (t/read-line* "First prompt (blank: none): ") str/trim) "")]
              (when (= :agy source) (t/message (str "starting agy in " cwd "…")))
              (async! #(call! :new-thread! (cond-> {:source source :title title}
                                             (= :agy source) (assoc :cwd cwd)
                                             model (assoc :model model)
                                             effort (assoc :effort effort)
                                             (seq body) (assoc :body body)))
                      (fn [id] (t/message (str "created " id)) (when (string? id) (swap! inbox assoc :goto id)) (refresh!))))))))))

(defn- fork!
  "Asks utkik to fork THREAD: {:id new-thread}, or {:message why} when it
  did not."
  [thread]
  (try (let [r (call! :fork-thread! {:thread thread})]
         {:id (if (map? r) (:thread r) r)})
       (catch clojure.lang.ExceptionInfo e
         {:message (if (= :unknown-command (:error (ex-data e)))
                     "this utkik cannot fork threads"
                     (str "not forked: " (ex-message e)))})))

(defcommand utkik-fork "Fork the agy thread: a new one that starts from its conversation so far (C)." []
  (let [thread (thread-here)]
    (if-not (agy? (thread-of thread))
      (t/message "C: only an agy thread forks")
      (do (t/message (str "forking " thread "…"))
          (async! #(fork! thread)
                  (fn [{:keys [id message]}]
                    (t/message (or message (str "forked " thread " as " id)))
                    (when id (swap! inbox assoc :goto id) (refresh!))))))))

(defcommand utkik-read "Mark the thread read (r, m)." []
  (let [thread (thread-here)] (act! :read! {:thread thread})))

(defcommand utkik-read-all "Mark every thread read (M)." [] (act! :read! {:all true} "all read"))

(defcommand utkik-unread "Mark the thread unread (U)." []
  (let [thread (thread-here)] (act! :unread! {:thread thread})))

(defcommand utkik-reopen "Bring an archived or snoozed thread back (u)." []
  (let [thread (thread-here)] (act! :reopen! {:thread thread} (str "reopened " thread))))

;;; Opening.

(defn- varv? [] (some? (resolve 'tern.mod.varv/open-worker!)))

(defn- kaj [& args]
  (let [{:keys [exit out err]} (apply t/sh (System/getenv "HOME") "kaj" "ctl" args)]
    (when-not (zero? exit) (throw (ex-info (str "kaj ctl " (first args) ": " (str/trim (str err out))) {})))
    out))

(defn- kaj-tabs []
  (try (:tabs ((requiring-resolve 'cheshire.core/parse-string) (kaj "status") true)) (catch Throwable _ [])))

(defn- b64 [s] (.encodeToString (java.util.Base64/getEncoder) (.getBytes (str s) "UTF-8")))

(def ^:private agy-alt-left "\u001b[91;3u")
(def ^:private agy-alt-right "\u001b[93;3u")

(defn- kaj-input! [pane s]
  (kaj "input" (str pane) (b64 s)))

(defn- kaj-read [pane]
  (try (kaj "read" (str pane)) (catch Throwable _ "")))

(defn- wait-agy-state [pane wanted timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (let [st (v/agy-screen-state (kaj-read pane))]
        (cond
          (contains? wanted st) st
          (>= (System/currentTimeMillis) deadline) st
          :else (do (Thread/sleep 40) (recur)))))))

(defn- kaj-agy-open-agent-view!
  "Bring an agy pane into Agent View split layout with the conversation list
  on the left and the chat pane focused on the right."
  [pane]
  (let [st (v/agy-screen-state (kaj-read pane))
        st (if (= :chat st)
             (do (kaj-input! pane agy-alt-left)
                 (wait-agy-state pane #{:agent-view-list :agent-view-chat} 2000))
             st)]
    (when (= :agent-view-list st)
      (kaj-input! pane agy-alt-right))))

(defn- kaj-agy-switch!
  "Select Kaj tab SLOT and switch its running agy in PANE to CONVERSATION,
  leaving Agent View open on the left and the conversation focused on the right."
  [slot pane conv]
  (kaj "tab.select" (str slot))
  (when (re-matches #"[A-Za-z0-9_-]{1,64}" (str conv))
    (let [st0 (v/agy-screen-state (kaj-read pane))]
      (when (not= :other st0)
        (let [st1 (if (#{:chat :agent-view-chat} st0)
                    (do (kaj-input! pane agy-alt-left)
                        (wait-agy-state pane #{:agent-view-list :agent-view-search} 1500))
                    st0)
              st2 (if (= :agent-view-search st1)
                    (do (kaj-input! pane "\u001b")
                        (wait-agy-state pane #{:agent-view-list} 1000))
                    st1)]
          (when (= :agent-view-list st2)
            (kaj-input! pane "/")
            (when (= :agent-view-search (wait-agy-state pane #{:agent-view-search} 1000))
              (kaj-input! pane (str "/resume " conv "\r"))
              (when (= :chat (wait-agy-state pane #{:chat} 2500))
                (kaj-agy-open-agent-view! pane)))))))))

(defn- kaj-agy-new!
  "Open a new Kaj tab in CWD running `agy --conversation CONV` and open
  Agent View on the left once agy is ready."
  [cwd conv]
  (let [out (str/trim (kaj "tab.new"))
        pane (or (some->> out (re-find #"\d+")) (throw (ex-info "kaj tab.new gave no pane" {})))
        cmd (str "agy --conversation " (v/sh-quote conv))]
    (kaj-input! pane (str (when-not (str/blank? (str cwd)) (str "cd " (v/sh-quote cwd) " && ")) cmd "\r"))
    (when (= :chat (wait-agy-state pane #{:chat :agent-view-list :agent-view-chat} 8000))
      (kaj-agy-open-agent-view! pane))))

(defn- run-action! [[verb a b c]]
  (case verb
    :varv ((resolve 'tern.mod.varv/open-worker!) a)
    :url (async! #(t/sh (System/getenv "HOME") "xdg-open" a))
    :kaj-select (async! #(kaj "tab.select" (str a)))
    :kaj-agy (async! #(kaj-agy-switch! a b c))
    :kaj-agy-new (async! #(kaj-agy-new! a b))
    :kaj-new (async! #(let [out (str/trim (kaj "tab.new"))
                            pane (or (some->> out (re-find #"\d+")) (throw (ex-info "kaj tab.new gave no pane" {})))]
                        (kaj-input! pane (str (when-not (str/blank? (str a)) (str "cd " (v/sh-quote a) " && ")) b "\r"))))
    :message (t/message a)))

(defn open-thread!
  "Open THREAD: utkik marks it read and answers its :jump, which RET follows
  (a varv Worker, a live or new Kaj tab for agy, a URL)."
  [thread]
  (let [{ext :external-id :keys [unlisted jump]} (thread-of thread)]
    (async! #(let [r (if unlisted {:jump jump} (call! :open! {:thread thread}))]
               (v/jump-action (:jump r) {:tabs (when (#{:agy :kaj-pane} (some-> r :jump :kind keyword)) (kaj-tabs)) :varv? (varv?) :ext ext}))
            (fn [action] (run-action! action) (refresh!)))))

(defn- thing-here []
  (let [[l c] (tern.core/line-col)]
    ((requiring-resolve 'tern.varv.view/thing-at) (tern.core/line-text l) c)))

(defcommand utkik-ret "Pick the option here, open a link, or open the thread (RET)." []
  (let [{:keys [line thread row]} (here)]
    (cond (rest-here) (show-more! (rest-here))
          (= :archived row) (do (swap! inbox update :show-archived not) (draw-list!))
          (current? list-buf) (when thread (open-thread! thread))
          (and line (v/option-at line)) (pick! (v/option-at line))
          (thing-here) (let [{:keys [url path]} (thing-here)]
                         (if url (run-action! [:url url]) (tern.core/open! path)))
          thread (open-thread! thread))))

(defcommand utkik-jjui "jjui in a new Kaj tab on a varv thread's workspace, found through tern.mod.varv (J)." []
  (let [th (thread-of (thread-here))]
    (if (and (= :varv (some-> (:source th) keyword)) (resolve 'tern.mod.varv/pane))
      (let [vcall (resolve 'tern.mod.varv/call!) pane (resolve 'tern.mod.varv/pane)]
        (async! #((pane 'workdir) (vcall {:command :thread :args {:id (:external-id th)}}))
                (fn [dir] (run-action! [:kaj-new (str dir) "jjui"]))))
      (t/message "J: only on a varv thread, with tern.mod.varv loaded"))))

;;; The composer.

(defn compose!
  "A box under the thread for TARGET, {:kind :answer :thread :card} or
  {:kind :note :thread}: C-n sends, C-c C-a attaches a file, C-c C-c keeps
  a draft, C-c C-k closes."
  [{:keys [kind thread card text] :as target}]
  (when-let [w (and (current? list-buf) (page-window))] (tern.core/select-window! (:index w)))
  (swap! inbox assoc :composing target)
  (if-let [w (window-of compose-buf)] (tern.core/select-window! (:index w)) (tern.core/split-below! 6))
  (tern.core/scratch! compose-buf (or text ""))
  (tern.core/readonly! false)
  (tern.core/set-lang! "markdown")
  (glass! :cursor true)
  (tern.core/set-cursor! (tern.core/buf-len))
  (when-not (= :insert (tern.core/mode)) (t/keys! "A"))
  (t/message (if (= :answer kind)
               (str "Answer " thread " card " card ": C-n sends, C-c C-c keeps it, C-c C-k discards")
               (str "Note on " thread ": C-n sends, C-c C-c keeps it, C-c C-k discards"))))

(defn- composed-text []
  (if (window-of compose-buf) (str/trim (str (buf-text compose-buf))) ""))

(defn- close-composer! []
  (swap! inbox dissoc :composing)
  (when (= :insert (tern.core/mode)) (t/keys! "<Esc>"))
  (when-let [h (handle-of compose-buf)]
    (when-let [w (window-of compose-buf)] (tern.core/select-window! (:index w)) (t/ex! "close"))
    (tern.core/kill-buffer! h)))

(defn- attachable
  "PATH as typed, as an absolute path from THREAD's directory."
  [thread path]
  (let [path (str/replace-first path #"^~(?=/)" (System/getProperty "user.home"))
        cwd (or (not-empty (str (get-in thread [:jump :cwd]))) (System/getProperty "user.dir"))]
    (if (str/starts-with? path "/") path (str cwd "/" path))))

(defcommand utkik-compose-attach "Attach a file or image to what an agy thread is sent (C-c C-a)." []
  (let [{:keys [thread attachments]} (:composing @inbox)
        th (thread-of thread)]
    (if-not (agy? th)
      (t/message "C-c C-a: only an agy thread takes files")
      (when-let [typed (some-> (t/read-line* "Attach file: ") str/trim not-empty)]
        (let [path (attachable th typed)
              files (vec (distinct (conj (vec attachments) path)))]
          (if-not (.isFile (java.io.File. path))
            (t/message (str "no file " path))
            (do (swap! inbox assoc-in [:composing :attachments] files)
                (t/message (str "attached " (str/join ", " (map #(last (str/split % #"/")) files)) ": C-n sends")))))))))

(defcommand utkik-compose-send "Send what the composer holds, with its attached files (C-n)." []
  (let [{:keys [kind thread card attachments]} (:composing @inbox)
        with-files #(cond-> % (seq attachments) (assoc :attachments attachments))
        typed (composed-text)
        ;; A utkik that cannot take :attachments ignores them; agy still finds
        ;; the files by the paths in the text.
        text (str/join "\n" (cons typed (when (seq attachments) (into ["" "Attached files:"] attachments))))]
    (cond (nil? kind) (t/message "nothing to send")
          (str/blank? typed) (t/message "write something first")
          :else (do (close-composer!)
                    (async! #(if (= :answer kind)
                               (do (call! :answer! {:thread thread :card card :text text})
                                   (call! :send! (with-files {:thread thread :card card})))
                               (call! :note! (with-files {:thread thread :text text})))
                            (fn [_] (t/message (str "sent " thread)) (refresh!)))))))

(defcommand utkik-compose-keep "Keep the answer or note as a draft without sending; a draft has no attached files (C-c C-c)." []
  (let [{:keys [kind thread card attachments]} (:composing @inbox)
        text (composed-text)]
    (close-composer!)
    (if (or (nil? kind) (str/blank? text))
      (t/message "nothing kept")
      (act! :answer! (cond-> {:thread thread :text text} (= :answer kind) (assoc :card card)) (str "kept as " thread "'s draft" (when (seq attachments) ", without the attached files"))))))

(defcommand utkik-compose-discard "Close the composer without sending (C-c C-k)." []
  (close-composer!)
  (t/message "discarded"))

;;; Going to a thread, and starting on a view.

(defn goto!
  "The inbox, at thread ID (a canonical id or a handle) once it shows."
  [id]
  (when id
    (when-free! :goto #(do (swap! inbox assoc :goto id :selected id)
                           (t/run-command "utkik-inbox")))))

(defn open-view!
  "View S: \"inbox\" or \"goto <id>\"."
  [s]
  (let [[verb a] (str/split (str/trim (str s)) #"\s+")]
    (case verb
      "inbox" (t/run-command "utkik-inbox")
      "goto" (goto! a)
      (t/error-message "utkik: no view" s))))

(defn start-from-env!
  "TERN_UTKIK, a view as open-view! takes it (inbox, goto <id>), in the
  desktop's colours."
  []
  (when-let [s (not-empty (System/getenv "TERN_UTKIK"))]
    (when-let [f (resolve 'tern.mod.varv/design-faces!)]
      (try (f) (catch Exception e (t/error-message "utkik: design tokens:" (ex-message e)))))
    (t/post! #(open-view! s))))

(defn- standalone?
  "Whether this Tern was started as utkik's inbox (`utkik inbox`)."
  []
  (some? (not-empty (System/getenv "TERN_UTKIK"))))

(defn frontend? [] (boolean (or (standalone?) @listener)))

(defn views [] (when (frontend?) [{:id "inbox" :title "Utkik inbox"}]))

(def ^:private mode-order [:off :observe :auto])

(defcommand utkik-cycle-mode "Cycle inferred accept-mode: off -> observe -> auto (g m)." []
  (let [cur (or (get-in @inbox [:policy :accept-mode]) :observe)
        i (.indexOf ^java.util.List mode-order cur)
        nxt (get mode-order (mod (inc (max 0 i)) (count mode-order)))]
    (act! :set-accept-mode! {:mode nxt} (str "utkik accept-mode: " (name nxt)) (str "accept-mode to " (name nxt) "…"))))

(defcommand utkik-ingest "Ingest a new trigger through utkik's Z3 policy gate and Jev classifier (g i)." []
  (when-let [text (not-empty (str/trim (str (t/read-line* "Ingest trigger (#design / #small optional): "))))]
    (act! :ingest! {:source :tern :actor :owner :kind :explicit :text text}
          #(str "ingested: " (or (:ticket %) (some-> (:verdict %) name) "ok")))))

(defcommand utkik-stop-ticket "Permanently withdraw the selected ticket's mandate (X)." []
  (let [tid (thread-here)]
    (if (str/starts-with? (str tid) "ticket:")
      (act! :stop-ticket! {:ticket tid :reason "Stopped from Tern"} (str "stopped mandate " tid) (str "stopping mandate " tid "…"))
      (t/message "X: only applies to a ticket thread"))))

;;; Keys: the varv Inbox's, plus c (new thread), C (fork), T (agy transcript), f (source filter), F (search), g m (mode), g i (ingest), X (stop mandate).

(def action-keys
  [["RET" "utkik-ret"] ["." "utkik-pick-recommended"] ["i" "utkik-answer"] ["s" "utkik-send"]
   ["A" "utkik-approve"] ["a" "utkik-accept"] ["d" "utkik-defer"] ["x" "utkik-cancel"] ["X" "utkik-stop-ticket"]
   ["D" "utkik-dismiss"] ["c" "utkik-new-thread"] ["C" "utkik-fork"] ["T" "utkik-transcript"] ["f" "utkik-filter"] ["F" "utkik-search"] ["r" "utkik-read"] ["m" "utkik-read"]
   ["M" "utkik-read-all"] ["U" "utkik-unread"] ["u" "utkik-reopen"] ["J" "utkik-jjui"]
   ["n" "utkik-next-decision"] ["p" "utkik-previous-decision"] ["o" "utkik-other-pane"]
   ["g v" "utkik-inbox-toggle-view"] ["g r" "utkik-inbox-refresh"] ["g m" "utkik-cycle-mode"]
   ["g i" "utkik-ingest"] ["g ?" "utkik-help"] ["S-TAB" "utkik-fold-all"] ["q" "utkik-quit"]])

(def inbox-keys (conj action-keys ["TAB" "utkik-fold"]))

(def list-keys
  (into action-keys [["j" "utkik-threads-next"] ["k" "utkik-threads-previous"] ["<down>" "utkik-threads-next"]
                     ["<up>" "utkik-threads-previous"] ["TAB" "utkik-other-pane"]]))

(def transcript-keys
  (into (vec (remove (comp #{"q" "S-TAB"} first) action-keys)) [["q" "utkik-transcript-quit"] ["TAB" "utkik-other-pane"]]))

(def compose-keys [["C-n" "utkik-compose-send"] ["C-c C-a" "utkik-compose-attach"] ["C-c C-c" "utkik-compose-keep"] ["C-c C-k" "utkik-compose-discard"]])

(defcommand utkik-help "The utkik keys of this buffer (g?)." []
  (let [ks (cond (current? list-buf) list-keys (current? transcript-buf) transcript-keys :else inbox-keys)]
    (swap! inbox assoc-in [:help-over (tern.core/window)] (:name (t/buffer)))
    (t/show-text! help-buf (str/join "\n" (cons "utkik keys   q closes"
                                                (for [[k c] (concat ks [["1-9" "utkik-pick-N"]] compose-keys)]
                                                  (format "%-8s %-26s %s" k c (first (str/split-lines (:doc (get @t/commands c) ""))))))))
    (t/wrap! true :local)
    (glass!)))

(defcommand utkik-help-quit "Close the help: each window shows the view it covered (q)." []
  (let [over (:help-over @inbox)
        h (handle-of help-buf)
        covered (for [w (tern.core/windows) :when (= h (:buffer w))] [w (get over (:index w))])
        back? (every? #(some-> (second %) handle-of) covered)]
    (doseq [[w n] covered :when back?] (in-window w #(display! n)))
    (swap! inbox dissoc :help-over)
    (when h (tern.core/kill-buffer! h))
    (if back? (redraw!) (t/run-command "utkik-inbox"))))

(defcommand utkik-quit "Close the inbox's views; in the Tern `utkik inbox` started, quit it (q)." []
  (if (standalone?)
    ;; The :quit hook stops listening. A file opened from a thread and left
    ;; unsaved asks first.
    (t/ex! (if (some #(and (:dirty %) (not (:scratch %))) (tern.core/buffers)) "qa" "qa!"))
    (do (unlisten!)
        ;; Not listening, sync-pane! leaves panes alone, so the list's closes here.
        (pair/sync! :utkik nil)
        (doseq [n [list-buf thread-buf outline-buf compose-buf help-buf transcript-buf]] (when-let [h (handle-of n)] (tern.core/kill-buffer! h)))
        (swap! inbox dissoc :composing :help-over :transcript)
        (t/ex! "only")
        (tern.core/status! ""))))

(defn bind-keys! []
  (doseq [b [thread-buf outline-buf] [k c] inbox-keys] (t/bind! [:buffer b] k c))
  (doseq [[k c] list-keys] (t/bind! [:buffer list-buf] k c))
  (doseq [[k c] transcript-keys] (t/bind! [:buffer transcript-buf] k c))
  (doseq [n (range 1 10) b [thread-buf outline-buf list-buf]] (t/bind! [:buffer b] (str n) (str "utkik-pick-" n)))
  (doseq [[k c] compose-keys] (t/bind! [:buffer compose-buf] k c))
  (t/bind! [:buffer help-buf] "q" "utkik-help-quit")
  (t/bind! [:normal] "SPC o u" "utkik-inbox" "Utkik inbox"))

;;; Panes: the thread list in a Kaj pane of its own under the thread's
;;; (tern.pair), which segel stacks with a gap, each pane its own glass.

(defn pane-rows
  "The rows the list's pane wants, the command line included; nil unless the
  split view shows."
  []
  (when (and (window-of list-buf) (page-window))
    (inc (:list-rows @config))))

(defn sync-pane!
  "The list's pane as the view wants it: made, sized, or closed. Only in the
  Tern that shows utkik, when :panes is on; a varv Inbox's pane in the same
  Tern is left alone (pair/sync!)."
  []
  (when (and (panes?) (frontend?) (pair/available?))
    (pair/sync! :utkik (pane-rows))))

(defn panes!
  "Whether the thread list shows in a Kaj pane of its own: true by default
  under Kaj, whatever TERN_UTKIK_PANES says. In init.clj,
  (tern.mod.utkik/panes! false)."
  [on]
  (swap! config assoc :panes (boolean on))
  (when-not on (pair/sync! :utkik nil)))

(defn- after-command! []
  (run-deferred!)
  (follow-list!))

(defn init! []
  (bind-keys!)
  ;; Closing the list's pane closes the view, as closing its window would.
  (t/add-hook! :pair-closed ::panes (fn [owner] (when (and (= :utkik owner) (frontend?)) (t/ex! "qa!"))))
  (t/every! ::panes 200 sync-pane!)
  (t/add-hook! :after-command ::follow after-command!)
  (t/every! ::follow 150 after-command!)
  (t/add-hook! :startup ::env start-from-env!)
  (t/add-hook! :quit ::listener unlisten!)
  (control/view-source! :utkik views open-view!))

(t/module! :utkik "Utkik's decision inbox: every source's threads and decision cards, from utkik serve." init!)
