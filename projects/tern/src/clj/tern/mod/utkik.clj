(ns tern.mod.utkik
  (:require [clojure.string :as str]
            [tern.api :as t :refer [defcommand]]
            [tern.control :as control]
            [tern.design :as design]
            [tern.doc :as doc]
            [tern.pair :as pair]
            [tern.utkik.agy :as agy]
            [tern.utkik.client :as client]
            [tern.utkik.view :as v]))

(declare varv tail-transcript! refresh! redraw! select! here reconcile! compose! show-selected! open-thread! open-varv-transcript! close-composer! composed-text draw-transcript-head! goto!)

(defn call!
  [command args]
  (client/request! command args))

(defn async!
  ([f] (async! f (fn [_])))
  ([f done] (async! f done nil))
  ([f done failed]
   (future
     (try (let [r (f)] (t/post! #(done r)))
          (catch Throwable e
            (t/post! #(do (when failed (failed e))
                          (t/error-message (str "utkik: " (or (ex-message e) e))))))))))

(defn act!
  [command args & [msg pending]]
  (when pending (t/message pending))
  (async! #(call! command args)
          (fn [r] (when msg (t/message (if (fn? msg) (msg r) msg))) (refresh!))))

(def list-buf "*utkik threads*")
(def thread-buf "*utkik thread*")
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

(defn- org-doc [text] (doc/org-blocks (str/split text #"\n" -1)))

(defn show!
  "Replaces the view NAME, its blocks and its cursor in one step, wherever it is on screen; no window changes."
  [name text & {:as opts}]
  (tern.core/replace-view! name text (merge {:lang "org" :glass true :cursor false :cursorline true} opts)))

(defn cursor-line [name]
  (if (current? name)
    (first (tern.core/line-col))
    (if-let [w (window-of name)] (in-window w #(first (tern.core/line-col))) 0)))

(defn goto-line! [name l]
  (let [f #(tern.core/set-cursor! (tern.core/pos l 0))]
    (if (current? name) (f) (some-> (window-of name) (in-window f)))))

(defonce config
  (atom {:list-rows 10 :panes nil}))

(defn panes?
  []
  (if-some [on (:panes @config)] on (not= "0" (System/getenv "TERN_UTKIK_PANES"))))

(defonce inbox
  (atom {:folds nil
         :seen-keys #{}
         :selected nil
         :show-archived false
         :filter nil
         :query nil
         :hits nil
         :data nil
         :full-cache {}
         :detail-stack []
         :loaded? false}))

(defn transcript
  "The transcript on the detail stack, if one is open."
  ([] (transcript @inbox))
  ([st] (some #(when (#{:transcript :varv-worker} (:kind %)) %) (:detail-stack st))))

(defn- update-transcript! [f & args]
  (swap! inbox update :detail-stack (partial mapv #(if (= transcript-buf (:buf %)) (apply f % args) %))))

(defn top-window
  "The detail pane's window: neither the list nor the composer."
  []
  (let [others (set (keep handle-of [list-buf compose-buf]))]
    (first (sort-by :y (remove (comp others :buffer) (tern.core/windows))))))

(defn- hits-of [{:keys [query hits]}]
  (when (and query (= query (:query hits))) (:threads hits)))

(defn shown-data
  ([] (shown-data @inbox))
  ([st]
   (let [hits (hits-of st)]
     (v/filter-text (v/filter-source (v/with-hits (:data st) hits) (:filter st)) (:query st) hits))))

(defn- now-ms [] (System/currentTimeMillis))

(defn text-cols []
  (max 20 (min 86 (dec (or (:w (top-window)) 81)))))

(defn- row-of [data id] (some #(when (= id (:id %)) %) (v/rows data)))

(defn- whole?
  "True when ROW needs no read of its own: only an archived thread does."
  [row]
  (or (nil? row) (contains? row :messages) (:unlisted row)))

(defn- cached
  "The cache entry {:row :seq :thread} for ROW, unless its row changed since. :thread is nil when the read failed."
  [cache row]
  (when-let [e (get cache (:id row))] (when (= row (:row e)) e)))

(defn- ready?
  "True when ROW can be drawn without its summary flashing by first."
  [cache row]
  (boolean (or (whole? row) (cached cache row))))

(defn- fresh?
  "True when a read of ROW would bring nothing new. An edit such as a draft can leave both the row and its
  :updated-at as they were, so only the event the state was read at, SEQ, tells; an older utkik gives none."
  [cache row seq]
  (boolean (or (whole? row) (when-let [e (cached cache row)] (and (:thread e) seq (= seq (:seq e)))))))

(defn- keep-read
  "CACHE with the read E, unless E failed and what is there can still be shown."
  [cache {:keys [row thread] :as e}]
  (if (or (nil? row) (and (nil? thread) (:thread (cached cache row)))) cache (assoc cache (:id row) e)))

(defn- listed [st id] (row-of (v/with-hits (:data st) (hits-of st)) id))

(defn thread-of
  ([id] (thread-of @inbox id))
  ([st id]
   (let [row (listed st id)]
     (if-let [f (when-not (whole? row) (:thread (cached (:full-cache st) row)))]
       (merge f (select-keys row [:bucket]))
       row))))

(defn- with-default-folds-for [st lines]
  (let [keys (set (map :key (v/outline lines)))
        new (remove (:seen-keys st) keys)]
    (if (seq new)
      (let [defaults (v/default-folds lines)]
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
  (let [{:keys [selected thread-shown] :as st} @inbox]
    ;; The view stays on the thread before until the read of this one lands, so that no summary flashes by.
    (when (and (handle-of thread-buf) (or (nil? thread-shown) (ready? (:full-cache st) (listed st selected))))
      (let [tl (thread-lines st selected)
            same? (= selected thread-shown)
            line (if (or (window-of thread-buf) (current? thread-buf)) (cursor-line thread-buf) (:thread-line st 0))
            before (when same? (place (:thread-lines st) (:thread-src st) line))
            st (swap! inbox with-default-folds-for tl)
            {vl :lines src :src} (v/fold-view tl (:folds st))
            line (if before (land tl src before) (or (v/first-card-line vl) 0))]
        (swap! inbox assoc :thread-lines tl :thread-src src :thread-view vl :thread-shown selected :thread-line line)
        (show! thread-buf (str/join "\n" vl) :wrap true :doc (doc/org-blocks vl) :cursor-line line :reset-top? (not same?))))))

(defn- list-cursor
  "The line for the cursor in the list now showing IDS: where it was on a row that is no thread, else the selected thread's."
  [{old :list-ids :keys [selected]} ids]
  (let [at (when (window-of list-buf) (cursor-line list-buf))
        row (get old at)
        line-of (fn [x] (when x (first (keep-indexed (fn [i id] (when (= x id) i)) ids))))]
    (or (cond (string? row) nil
              (= old (vec ids)) (when at (min at (count ids)))
              :else (line-of row))
        (line-of selected))))

(defn draw-list! []
  (when (handle-of list-buf)
    (let [{:keys [show-archived loaded? policy] :as st} @inbox
          w (or (some-> (window-of list-buf) :w) 60)
          {:keys [lines ids] rows :doc} (when loaded? (v/list-lines (shown-data st) (max 30 (- w 2)) (now-ms) show-archived policy))
          text (if loaded? (str/join "\n" lines) "Loading…")]
      (swap! inbox assoc :list-ids (vec ids))
      (show! list-buf text
             :doc (if loaded? (doc/list-blocks rows) (org-doc text))
             :cursor-line (list-cursor st ids)))))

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
  (when @listener (badge!))
  (draw-list!)
  (draw-thread!)
  (draw-transcript-head!))

(defn- focus-now []
  (cond (current? list-buf) :list (current? compose-buf) :compose :else :detail))

(defn- focus! [k]
  (when-let [w (or (case k :list (window-of list-buf) :compose (window-of compose-buf) nil) (top-window))]
    (tern.core/select-window! (:index w))))

(defn- detail-handle []
  (let [{:keys [buf buf-handle]} (peek (:detail-stack @inbox))]
    (or buf-handle (some-> buf handle-of) (handle-of thread-buf))))

(defn- laid-out? []
  (let [top (top-window) bottom (window-of list-buf)]
    (and top bottom
         (< (:y top) (:y bottom))
         (= [(:x top) (:w top)] [(:x bottom) (:w bottom)])
         (= (count (tern.core/windows)) (if (window-of compose-buf) 3 2)))))

(def ^:private drawer-rows 6)

(defn- lay-out!
  "Makes the screen the detail pane over the thread list, with an open composer inside the detail pane; windows already so stay."
  []
  (doseq [n [thread-buf list-buf] :when (not (handle-of n))] (show! n "" :wrap (= n thread-buf)))
  (let [h (detail-handle)]
    (if (laid-out?)
      (when (not= h (:buffer (top-window))) (in-window (top-window) #(tern.core/show-buffer! h)))
      (do (t/ex! "only")
          (tern.core/show-buffer! h)
          (tern.core/split-below! (:list-rows @config))
          (tern.core/show-buffer! (handle-of list-buf))
          (when-let [c (and (:composing @inbox) (handle-of compose-buf))]
            (tern.core/select-window! (:index (top-window)))
            (tern.core/split-below! drawer-rows)
            (tern.core/show-buffer! c))))))

(defn reconcile!
  "Makes the screen what @inbox says, in one go, with the cursor in the pane FOCUS."
  [focus]
  (lay-out!)
  (redraw!)
  (focus! focus))

(defn- discard!
  [{:keys [kind buf buf-handle ours?]}]
  (when-not (some #(= buf (:buf %)) (:detail-stack @inbox))
    (when (= :varv-worker kind) ((varv 'forget-transcript!) buf))
    (when (= :file kind) (t/unbind! [[:buffer buf]] "q"))
    (when-let [b (some #(when (= (or buf-handle (handle-of buf)) (:handle %)) %) (tern.core/buffers))]
      (when (or (not= :file kind) (and ours? (not (:dirty b)))) (tern.core/kill-buffer! (:handle b))))))

(defn- drop-details!
  "Takes the overlays PRED holds for off the detail stack, then discards their buffers, which no window shows by then."
  [pred focus]
  (let [{gone true kept false} (group-by (comp boolean pred) (:detail-stack @inbox))]
    (swap! inbox assoc :detail-stack (vec kept))
    (reconcile! focus)
    (run! discard! gone)))

(defn- keep-thread-line! []
  (when (window-of thread-buf) (swap! inbox assoc :thread-line (cursor-line thread-buf))))

(defn- push-detail!
  "Puts the overlay E, whose buffer exists, over the detail pane and the cursor in it."
  [e]
  (keep-thread-line!)
  (swap! inbox update :detail-stack #(conj (vec (remove (comp #{(:buf e)} :buf) %)) e))
  (reconcile! :detail))

(defonce ^:private deferred (atom (sorted-map)))

(defn- composing? [] (current? compose-buf))

(defn- when-free!
  [k f]
  (if (composing?)
    (swap! deferred assoc k f)
    (do (swap! deferred dissoc k) (f)))
  nil)

(defn- run-deferred!
  []
  (when (and (seq @deferred) (not (composing?)))
    (let [kfs @deferred]
      (reset! deferred (sorted-map))
      (doseq [[k f] kfs] (when-free! k f)))))

(defonce ^:private refreshing (atom :idle))

(defn- read-thread
  "The cache entry of a read of ROW, whose list was read at the event SEQ."
  [row seq]
  {:row row :seq seq :thread (try (call! :thread {:id (:id row)}) (catch Exception _ nil))})

(defn- with-read
  "ST showing DATA, with the thread selected that is then the one to see."
  [st data]
  (let [before (v/shown-ids (shown-data st) (:show-archived st))
        st' (assoc st :data data :loaded? true)
        d' (shown-data st')
        now (v/shown-ids d' (:show-archived st'))
        goto (some #{(:goto st)} now)]
    (cond-> (assoc st' :selected (or goto (v/choose (:selected st) before now (set (v/waiting-ids d')))))
      goto (dissoc :goto))))

(defn- read-inbox
  "Everything a frame of the inbox needs; when the thread that will be selected is archived, it is read along."
  [{:keys [full-cache] :as st}]
  (let [data (call! :sections {:include-archived true :full :live})
        row (row-of data (:selected (with-read st data)))]
    {:data data
     :policy (try (call! :policy {}) (catch Throwable _ nil))
     :entry (when-not (fresh? full-cache row (:seq data)) (read-thread row (:seq data)))}))

(defn- apply-read!
  [{:keys [data policy entry]}]
  (let [old @inbox
        rows (into {} (map (juxt :id identity)) (v/rows data))]
    (when-not (and (:loaded? old) (nil? entry) (nil? (:goto old)) (= data (:data old)) (= (or policy (:policy old)) (:policy old)))
      (swap! inbox (fn [st]
                     (cond-> (assoc (with-read st data)
                                    :full-cache (into {} (filter (fn [[id e]] (= (rows id) (:row e))))
                                                      (keep-read (:full-cache st) entry)))
                       policy (assoc :policy policy))))
      (redraw!)
      (let [{:keys [selected full-cache] :as st} @inbox]
        (when (or (not= selected (:selected old))
                  (and (not= selected (:id (:row entry))) (not (fresh? full-cache (listed st selected) (:seq data)))))
          (show-selected!))))))

(defn- read-landed! [r]
  (let [again (= :again @refreshing)]
    (reset! refreshing :idle)
    (when-free! :read #(apply-read! r))
    (when again (refresh!))))

(defn- read-failed! [_] (reset! refreshing :idle))

(defn refresh!
  []
  (if (not= :idle @refreshing)
    (reset! refreshing :again)
    (let [st @inbox]
      (reset! refreshing :running)
      (async! #(read-inbox st) read-landed! read-failed!))))

(def ^:private first-read-ms
  "How long the first frame waits for utkik; a slower read lands later."
  250)

(defn- first-read!
  []
  (if (not= :idle @refreshing)
    (refresh!)
    (let [st @inbox
          _ (reset! refreshing :running)
          reading (future (try (read-inbox st) (catch Throwable e e)))
          r (deref reading first-read-ms nil)]
      (if (map? r)
        (read-landed! r)
        (async! #(let [r @reading] (if (map? r) r (throw r))) read-landed! read-failed!)))))

(defonce ^:private loader (atom {:running false :wanted nil}))

(defn- run-loader! []
  (when-let [id (let [{:keys [running wanted]} @loader]
                  (when (and (not running) wanted) (swap! loader assoc :running true :wanted nil) wanted))]
    (let [st @inbox
          asked-for (listed st id)
          seq (:seq (:data st))]
      (async! #(read-thread asked-for seq)
              (fn [e]
                (swap! loader assoc :running false)
                (when-not (:thread e) (t/message (str "utkik did not give " id "; gr reads it again")))
                (let [st (swap! inbox update :full-cache keep-read e)]
                  (when (= id (:selected st))
                    ;; Asked again only when the thread changed meanwhile, so a read that fails is not repeated for ever.
                    (when-not (= [asked-for seq] [(listed st id) (:seq (:data st))])
                      (swap! loader update :wanted #(or % id)))
                    (when-free! :thread draw-thread!)))
                (run-loader!))
              (fn [_] (swap! loader assoc :running false) (run-loader!))))))

(defn- show-selected!
  "Shows the selected thread, reading it when needed; the list's cursor stays."
  []
  (let [{:keys [detail-stack] id :selected :as st} @inbox
        of-another? #(and (:thread %) (not= id (:thread %)))]
    (if (some of-another? detail-stack)
      (drop-details! of-another? (focus-now))
      (draw-thread!))
    (swap! loader assoc :wanted (when-not (fresh? (:full-cache st) (listed st id) (:seq (:data st))) id))
    (run-loader!)))

(defn select!
  [id]
  (let [st (swap! inbox assoc :selected id)]
    (when-let [i (first (keep-indexed #(when (= %2 id) %1) (:list-ids st)))]
      (when (not= i (cursor-line list-buf)) (goto-line! list-buf i)))
    (show-selected!)))

(defn listen!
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

(defn here
  []
  (let [n (:name (t/buffer))
        [l _] (tern.core/line-col)
        st @inbox]
    (cond
      (= n list-buf) (let [id (get (:list-ids st) l)] {:thread (when (string? id) id) :row id})
      (= n thread-buf) (let [i (get (:thread-src st) l)
                             tl (:thread-lines st)]
                         {:thread (:thread-shown st) :card (when i (v/card-at tl i)) :line (when i (get tl i)) :key (when i (v/key-at tl i))})
      (= n compose-buf) (select-keys (:composing st) [:thread :card])
      (= n transcript-buf) {:thread (:thread (transcript st))}
      :else {})))

(defn thread-here [] (or (:thread (here)) (throw (ex-info "no thread here" {}))))

(defn- card-of-kind
  [{:keys [thread card]} kinds]
  (if (and card (contains? kinds (second card)))
    card
    (when-let [c (some #(when (contains? kinds (keyword (name (:kind %)))) %) (v/open-cards (thread-of thread)))]
      [(str (:short-id c)) (keyword (name (:kind c)))])))

(defn follow-list!
  []
  (when (current? list-buf)
    (let [{:keys [thread]} (here)]
      (when (and thread (not= thread (:selected @inbox))) (select! thread)))))

(defn open-pane!
  "Puts the thread list in a Kaj pane of its own for as long as the inbox is open, before the next frame. A pane another view still holds is asked for again after each command."
  []
  (let [ours? (contains? #{nil :utkik} (:owner @pair/state))]
    (swap! inbox assoc :pane-wanted? (not ours?))
    (when (and ours? (panes?) (pair/available?))
      (pair/start-sync! (inc (:list-rows @config)) :utkik 500))))

(defcommand utkik-inbox "Utkik's inbox: the selected thread over every source's threads." []
  (listen!)
  (let [loaded? (:loaded? @inbox)]
    (when-not loaded? (first-read!))
    (open-pane!)
    (drop-details! (constantly true) :list)
    (when loaded? (refresh!))))

(defcommand utkik-return "Back from what covers the thread to the view and pane it was opened from, with nothing read again (q)." []
  (let [{:keys [buf return-focus] :as e} (peek (:detail-stack @inbox))]
    (if (and e (current? buf))
      (drop-details! #(= buf (:buf %)) return-focus)
      (reconcile! :list))))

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
      (do (select! target) (draw-list!))
      (t/message "no thread waits on a decision"))))

(defcommand utkik-next-decision "Next thread that needs a decision (n)." [] (step-waiting! 1))
(defcommand utkik-previous-decision "Previous thread that needs a decision (p)." [] (step-waiting! -1))

(defn- page! [n]
  (when-let [w (top-window)] (tern.core/scroll-window! (:index w) n)))

(defcommand utkik-page-down "Page the detail pane down (M-j), also from the thread list." [] (page! 1))
(defcommand utkik-page-up "Page the detail pane up (M-k), also from the thread list." [] (page! -1))

(defn other-pane! [] (focus! (if (current? list-buf) :detail :list)))

(defcommand utkik-other-pane "Move between the thread and the thread list (o; TAB in the list)." [] (other-pane!))

(defcommand utkik-fold "Fold or unfold the heading here (TAB)." []
  (when-let [k (:key (here))]
    (swap! inbox update :folds #(if (contains? % k) (disj % k) (conj (or % #{}) k)))
    (redraw!)))

(defcommand utkik-fold-all "Fold every subheading, or unfold them all (S-TAB)." []
  (swap! inbox (fn [{:keys [thread-lines folds] :as st}]
                 (assoc st :folds (if (seq folds) #{} (set (filter #(str/includes? % "/") (map :key (v/outline (or thread-lines []))))))))) 
  (redraw!))

(defn- select-shown!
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

(defn- agy? [thread] (= :agy (some-> (:source thread) keyword)))

(def ^:private first-steps
  "How many of a transcript's newest steps a view starts with."
  300)

(def ^:private transcript-hint "  i write · a archive · x cancel or archive · u reopen · O open in agy · q back")

(defn- transcript-text [{:keys [head body]}]
  (str/join "\n" (list* head transcript-hint (or (seq body) ["  agy has written no transcript yet"]))))

(defn- draw-transcript!
  "Draws the agy transcript; a cursor on the last line, or none yet, goes to the new last line."
  []
  (let [text (transcript-text (transcript))
        w (window-of transcript-buf)
        [line old-end] (when w (in-window w (fn [] [(first (tern.core/line-col)) (dec (tern.core/line-count))])))
        end (count (filter #{\newline} text))]
    (show! transcript-buf text :wrap true :doc (org-doc text) :cursor-line (if (= line old-end) end line))))

(defn- transcript-head [id] (some-> (thread-of id) (v/title-line (now-ms))))

(defn- varv
  [sym]
  (resolve (symbol "tern.mod.varv" (name sym))))

(defn- varv-transcript? [] (= :varv-worker (:kind (transcript))))

(defn draw-transcript-head!
  []
  (when-let [{:keys [thread head]} (when-not (varv-transcript?) (transcript))]
    (when-let [now (transcript-head thread)]
      (when (and (not= now head) (handle-of transcript-buf))
        (update-transcript! assoc :head now)
        (draw-transcript!)))))

(defn- tail-agy!
  []
  (when-let [{:keys [file offset cols]} (transcript)]
    (let [{:keys [steps reset] offset' :offset} (agy/read-steps file offset)
          lines (vec (mapcat #(agy/step-lines % cols) steps))]
      (update-transcript! #(-> % (assoc :offset offset') (update :body (if reset (constantly lines) (fn [b] (into b lines))))))
      (when (or reset (seq lines)) (draw-transcript!)))))

(defn tail-transcript!
  []
  (if (varv-transcript?) ((varv 'tail!) transcript-buf) (tail-agy!)))

(defn open-transcript!
  [{:keys [id external-id]}]
  (let [file (agy/transcript-file (agy/brain-dir) external-id)
        {:keys [steps offset]} (agy/read-steps file nil)
        cols (text-cols)
        e {:kind :transcript :buf transcript-buf :thread id :return-focus (focus-now) :file file :offset offset :cols cols :head (transcript-head id)
           :body (vec (mapcat #(agy/step-lines % cols) (take-last first-steps steps)))}]
    (show! transcript-buf "" :wrap true)
    (push-detail! e)
    (draw-transcript!)
    (t/every! ::transcript 500 tail-transcript!)))

(defn- style-worker!
  "Gives a Worker's transcript its blocks, in the frame that has its new text."
  [name]
  (when (and (= transcript-buf name) (varv-transcript?))
    (when-let [text (buf-text name)] (tern.core/set-doc! (handle-of name) (org-doc text)))))

(defn open-varv-transcript!
  [id vt]
  (let [back (focus-now)
        from (:name (t/buffer))]
    (cond (and (varv-transcript?) (= id (:thread (transcript))) (window-of transcript-buf)) (focus! :detail)
          (not (varv 'fetch-worker!)) (t/message (str vt ": tern.mod.varv is not loaded, so its Worker cannot open here"))
          :else
          ((varv 'fetch-worker!)
           vt nil
           #(and (not (window-of compose-buf)) (window-of from) (= id (:selected @inbox)))
           (fn [worker]
             (show! transcript-buf "" :wrap true)
             (push-detail! {:kind :varv-worker :buf transcript-buf :thread id :return-focus back})
             ((varv 'read-transcript!) transcript-buf worker)
             (t/every! ::transcript 500 tail-transcript!)
             (act! :read! {:thread id}))))))

(defn- open-file!
  "Opens PATH over the detail pane; q there comes back."
  [path thread]
  (let [back (focus-now)
        had (set (map :handle (tern.core/buffers)))]
    (focus! :detail)
    (keep-thread-line!)
    (tern.core/open! (str path))
    (let [{:keys [handle name]} (t/buffer)]
      (t/bind! [:buffer name] "q" "utkik-return")
      (push-detail! {:kind :file :buf name :buf-handle handle :path path :ours? (not (had handle)) :thread thread :return-focus back}))))

(defcommand utkik-transcript "The agy thread's or varv Worker's transcript, followed as it grows; q closes it (T)." []
  (let [{:keys [id] :as th} (thread-of (thread-here))
        vt (v/varv-thread-id th)]
    (cond vt (open-varv-transcript! id vt)
          (agy? th) (open-transcript! th)
          :else (t/message "T: only on an agy or varv thread"))))

(defcommand utkik-transcript-fold "On a Worker's tool result, show it whole, or cut it again; elsewhere, move to the thread list (TAB)." []
  (or (when (varv-transcript?) ((varv 'fold-result!))) (other-pane!)))

(defcommand utkik-transcript-reload "Read the Worker's transcript again, with the thread's Workers; on an agy thread, reload the inbox (gr)." []
  (if (varv-transcript?) ((varv 'reload-transcript!)) (refresh!)))

(defn- step-worker! [n]
  (if (varv-transcript?) ((varv 'step-worker!) n) (t/message "[w and ]w: only in a varv Worker's transcript")))

(defcommand utkik-transcript-previous-worker "The transcript of the varv thread's Worker before this one ([w)." [] (step-worker! -1))
(defcommand utkik-transcript-next-worker "The transcript of the varv thread's Worker after this one (]w)." [] (step-worker! 1))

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

(defn- write-to-worker!
  []
  (when (and (varv-transcript?) (current? transcript-buf))
    (let [{:keys [target]} (get @@(varv 'transcripts) transcript-buf)
          {:keys [kind vt attachments]} (:composing @inbox)
          typed (when (and (= :worker kind) (= vt target)) (not-empty (composed-text)))]
      (compose! {:kind :worker :thread (:thread (transcript)) :vt target
                 :attachments (when typed attachments) :text (or typed ((varv 'take-unsent!) target))})
      true)))

(defcommand utkik-answer "Answer the card here in your own words, or write a note; in a Worker's transcript, write to that Worker. C-n sends, C-c C-c keeps an answer or note as a draft (i)." []
  (let [h (here)]
    (when-let [thread (and (not (write-to-worker!)) (:thread h))]
      (let [[sid] (card-of-kind h #{:choice :approval :draft})
            th (thread-of thread)
            c (when sid (v/card-by-id th sid))]
        (if (:unlisted th)
          (t/message "utkik does not have this conversation, so it cannot take a note; O opens it in agy")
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

(defcommand utkik-read-design "Open the design spec of the approval card here, to read before approving (R)." []
  (let [h (here)
        th (some-> (:thread h) thread-of)
        sid (some-> (and (:thread h) (card-of-kind h #{:approval})) first)
        path (some-> th (v/card-by-id sid) :stale-meta :spec-path)]
    (if (seq path)
      (open-file! path (:thread h))
      (t/message "no design spec on this card"))))

(defn- triage-card [h] (when (:thread h) (card-of-kind h #{:triage})))

(defn- on-triage? [h] (= :triage (second (:card h))))

(defn- leave!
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
  []
  (let [home (System/getProperty "user.home")
        other "another directory…"
        w (t/select "Start agy in: " (conj (v/agy-dirs (:data @inbox) (System/getProperty "user.dir")) other))]
    (if (= other w)
      (some-> (t/read-line* "Directory: " (str home "/")) str/trim not-empty (str/replace-first #"^~(?=/|$)" home))
      w)))

(defn- ask-agy-model
  []
  (let [other "other…"
        choices (conj (into (mapv first v/agy-models) ["default"]) other)]
    (when-let [w (t/select "Model: " choices)]
      (if (= other w)
        (when-let [m (some-> (t/read-line* "Model id or label: ") str/trim not-empty)]
          {:model m})
        {:model (v/agy-model-id w)}))))

(defn- ask-agy-effort
  []
  (when-let [w (t/select "Effort: " (conj v/agy-efforts "default"))]
    {:effort (when-not (= "default" w) w)}))

(defcommand utkik-new-thread "Start a new thread: local, or agy in a directory with model, effort and optional first prompt (c)." []
  (when-let [source (some-> (t/select "New thread: " ["local" "agy"]) keyword)]
    (when-let [cwd (if (= :agy source) (ask-dir) "")]
      (when-let [{:keys [model]} (if (= :agy source) (ask-agy-model) {})]
        (when-let [{:keys [effort]} (if (= :agy source) (ask-agy-effort) {})]
          (when-let [title (some-> (t/read-line* (str "New " (name source) " thread: ")) str/trim not-empty)]
            (when-let [body (if (= :agy source) (some-> (t/read-line* "First prompt (blank: none): ") str/trim) "")]
              (when (= :agy source) (t/message (str "starting agy in " cwd "…")))
              (async! #(call! :new-thread! (cond-> {:source source :title title}
                                             (= :agy source) (assoc :cwd cwd)
                                             model (assoc :model model)
                                             effort (assoc :effort effort)
                                             (seq body) (assoc :body body)))
                      (fn [id] (t/message (str "created " id)) (when (string? id) (swap! inbox assoc :goto id)) (refresh!))))))))))

(defn- fork!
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

(defcommand utkik-read "Mark the thread read (r, m); the cursor steps to the next row so the read one's move doesn't drag it along." []
  (let [thread (thread-here)
        st @inbox
        ids (v/shown-ids (shown-data st) (:show-archived st))
        i (first (keep-indexed #(when (= %2 thread) %1) ids))
        next-id (when (and i (= thread (:selected st))) (or (get ids (inc i)) (when (pos? i) (get ids (dec i)))))]
    (when next-id (swap! inbox assoc :goto next-id))
    (act! :read! {:thread thread})))

(defcommand utkik-read-all "Mark every thread read (M)." [] (act! :read! {:all true} "all read"))

(defcommand utkik-unread "Mark the thread unread (U)." []
  (let [thread (thread-here)] (act! :unread! {:thread thread})))

(defcommand utkik-reopen "Bring an archived or snoozed thread back (u)." []
  (let [thread (thread-here)] (act! :reopen! {:thread thread} (str "reopened " thread))))

(defn- varv? [] (some? (varv 'fetch-worker!)))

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
  [pane]
  (let [st (v/agy-screen-state (kaj-read pane))
        st (if (= :chat st)
             (do (kaj-input! pane agy-alt-left)
                 (wait-agy-state pane #{:agent-view-list :agent-view-chat} 2000))
             st)]
    (when (= :agent-view-list st)
      (kaj-input! pane agy-alt-right))))

(defn- kaj-agy-switch!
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
  [cwd conv]
  (let [out (str/trim (kaj "tab.new"))
        pane (or (some->> out (re-find #"\d+")) (throw (ex-info "kaj tab.new gave no pane" {})))
        cmd (str "agy --conversation " (v/sh-quote conv))]
    (kaj-input! pane (str (when-not (str/blank? (str cwd)) (str "cd " (v/sh-quote cwd) " && ")) cmd "\r"))
    (when (= :chat (wait-agy-state pane #{:chat :agent-view-list :agent-view-chat} 8000))
      (kaj-agy-open-agent-view! pane))))

(defn- run-action! [[verb a b c]]
  (case verb
    :url (async! #(t/sh (System/getenv "HOME") "xdg-open" a))
    :kaj-select (async! #(kaj "tab.select" (str a)))
    :kaj-agy (async! #(kaj-agy-switch! a b c))
    :kaj-agy-new (async! #(kaj-agy-new! a b))
    :kaj-new (async! #(let [out (str/trim (kaj "tab.new"))
                            pane (or (some->> out (re-find #"\d+")) (throw (ex-info "kaj tab.new gave no pane" {})))]
                        (kaj-input! pane (str (when-not (str/blank? (str a)) (str "cd " (v/sh-quote a) " && ")) b "\r"))))
    :message (t/message a)))

(defn open-thread!
  [thread]
  (let [{ext :external-id :keys [unlisted jump]} (thread-of thread)]
    (async! #(let [r (if unlisted {:jump jump} (call! :open! {:thread thread}))]
               (v/jump-action (:jump r) {:tabs (when (#{:agy :kaj-pane} (some-> r :jump :kind keyword)) (kaj-tabs)) :varv? (varv?) :ext ext}))
            (fn [[verb vt :as action]]
              (if (= :varv verb) (open-varv-transcript! thread vt) (run-action! action))
              (refresh!)))))

(defn- thing-here []
  (let [[l c] (tern.core/line-col)]
    ((requiring-resolve 'tern.varv.view/thing-at) (tern.core/line-text l) c)))

(defn- open-page!
  [thread]
  (let [th (thread-of thread)
        vt (v/varv-thread-id th)]
    (cond (and vt (current? transcript-buf)) (t/message "no path or URL here; q goes back")
          vt (open-varv-transcript! thread vt)
          (not (agy? th)) (open-thread! thread)
          (current? transcript-buf) (t/message "q goes back; O opens it in agy")
          :else (open-transcript! th))))

(defcommand utkik-open "Open the thread where it runs: agy's own view, a varv Worker's transcript here, or its link (O)." []
  (let [thread (thread-here)]
    (if-let [vt (v/varv-thread-id (thread-of thread))] (open-varv-transcript! thread vt) (open-thread! thread))))

(defcommand utkik-ret "Pick the option here, open a link, or open the thread: an agy or varv one as its transcript here, any other where it runs (RET)." []
  (let [{:keys [line thread row]} (here)]
    (cond (= :archived row) (do (swap! inbox update :show-archived not) (draw-list!))
          (current? list-buf) (when thread (open-page! thread))
          (and line (v/option-at line)) (pick! (v/option-at line))
          (thing-here) (let [{:keys [url path]} (thing-here)]
                         (if url (run-action! [:url url]) (open-file! path thread)))
          thread (open-page! thread))))

(defcommand utkik-jjui "jjui in a new Kaj tab on a varv thread's workspace, found through tern.mod.varv (J)." []
  (let [th (thread-of (thread-here))]
    (if (and (= :varv (some-> (:source th) keyword)) (resolve 'tern.mod.varv/pane))
      (let [vcall (resolve 'tern.mod.varv/call!) pane (resolve 'tern.mod.varv/pane)]
        (async! #((pane 'workdir) (vcall {:command :thread :args {:id (:external-id th)}}))
                (fn [dir] (run-action! [:kaj-new (str dir) "jjui"]))))
      (t/message "J: only on a varv thread, with tern.mod.varv loaded"))))

(defn compose!
  [{:keys [kind thread card text vt] :as target}]
  (let [open? (window-of compose-buf)
        back (if open? (get-in @inbox [:composing :return-focus] :detail) (focus-now))]
    (when-not (laid-out?) (reconcile! :detail))
    (swap! inbox assoc :composing (assoc target :return-focus back))
    (focus! (if open? :compose :detail))
    (when-not open? (tern.core/split-below! drawer-rows)))
  (tern.core/scratch! compose-buf (or text ""))
  (tern.core/readonly! false)
  (tern.core/set-lang! "markdown")
  (glass! :cursor true)
  (tern.core/set-cursor! (tern.core/buf-len))
  (when-not (= :insert (tern.core/mode)) (t/keys! "A"))
  (t/message (case kind
               :answer (str "Answer " thread " card " card ": C-n sends, C-c C-c keeps it, C-c C-k discards")
               :worker ((varv 'worker-hint) vt)
               :ingest "New request to utkik (#design / #small optional): C-n sends, C-c C-a attaches, C-c C-k discards"
               (str "Note on " thread ": C-n sends, C-c C-c keeps it, C-c C-k discards"))))

(defn- composed-text []
  (if (window-of compose-buf) (str/trim (str (buf-text compose-buf))) ""))

(defn- close-composer! []
  (let [back (get-in @inbox [:composing :return-focus] :detail)]
    (swap! inbox dissoc :composing)
    (when (= :insert (tern.core/mode)) (t/keys! "<Esc>"))
    (when-let [h (handle-of compose-buf)]
      (when-let [w (window-of compose-buf)] (tern.core/select-window! (:index w)) (t/ex! "close"))
      (tern.core/kill-buffer! h))
    (focus! back)
    (run-deferred!)))

(defn- attachable
  [thread path]
  (let [path (str/replace-first path #"^~(?=/)" (System/getProperty "user.home"))
        cwd (or (not-empty (str (get-in thread [:jump :cwd]))) (System/getProperty "user.dir"))]
    (if (str/starts-with? path "/") path (str cwd "/" path))))

(defcommand utkik-compose-attach "Attach a file or image to what an agy thread, a varv Worker or an ingest request is sent (C-c C-a)." []
  (let [{:keys [kind thread attachments]} (:composing @inbox)
        th (when thread (thread-of thread))]
    (if-not (or (#{:ingest :worker} kind) (agy? th))
      (t/message "C-c C-a: only an agy thread, a varv Worker or ingest takes files")
      (when-let [typed (some-> (t/read-line* "Attach file: ") str/trim not-empty)]
        (let [path (attachable th typed)
              files (vec (distinct (conj (vec attachments) path)))]
          (if-not (.isFile (java.io.File. path))
            (t/message (str "no file " path))
            (do (swap! inbox assoc-in [:composing :attachments] files)
                (t/message (str "attached " (str/join ", " (map #(last (str/split % #"/")) files)) ": C-n sends")))))))))

(defcommand utkik-compose-send "Send what the composer holds, with its attached files (C-n)." []
  (let [{:keys [kind thread card attachments vt]} (:composing @inbox)
        with-files #(cond-> % (seq attachments) (assoc :attachments attachments))
        typed (composed-text)
        text (str/join "\n" (cons typed (when (seq attachments) (into ["" "Attached files:"] attachments))))]
    (cond (nil? kind) (t/message "nothing to send")
          (and (str/blank? typed) (not (and (= :ingest kind) (seq attachments)))) (t/message "write something first")
          (= :worker kind)
          (do (close-composer!)
              (async! #((varv 'steer-worker!) vt text) #(t/message ((varv 'steered-message) vt %))))
          (= :ingest kind)
          (do (close-composer!)
              (async! #(call! :ingest! (with-files {:source :tern :actor :owner :kind :explicit :text typed :async true}))
                      (fn [r] (t/message (str "ingested: " (or (:ticket r) (some-> (:verdict r) name) "ok"))) (refresh!))))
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
    (cond (= :worker kind) (t/message "discarded: a message to a Worker has no draft")
          (or (nil? kind) (str/blank? text)) (t/message "nothing kept")
          (= :ingest kind) (t/message "discarded: only thread answers and notes keep a draft")
          :else (act! :answer! (cond-> {:thread thread :text text} (= :answer kind) (assoc :card card)) (str "kept as " thread "'s draft" (when (seq attachments) ", without the attached files"))))))

(defcommand utkik-compose-discard "Close the composer without sending (C-c C-k)." []
  (close-composer!)
  (t/message "discarded"))

(defn goto!
  [id]
  (when id
    (when-free! :goto #(do (swap! inbox assoc :goto id :selected id)
                           (t/run-command "utkik-inbox")))))

(defn open-view!
  [s]
  (let [[verb a] (str/split (str/trim (str s)) #"\s+")]
    (case verb
      "inbox" (t/run-command "utkik-inbox")
      "goto" (goto! a)
      (t/error-message "utkik: no view" s))))

(defn start-from-env!
  []
  (when-let [s (not-empty (System/getenv "TERN_UTKIK"))]
    (try (design/design-faces!) (catch Exception e (t/error-message "utkik: design tokens:" (ex-message e))))
    (t/post! #(open-view! s))))

(defn- standalone?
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
    (act! :ingest! {:source :tern :actor :owner :kind :explicit :text text :async true}
          #(str "ingested: " (or (:ticket %) (some-> (:verdict %) name) "ok")))))

(defcommand utkik-ingest-compose "Compose a multi-line request to ingest into utkik, with optional attachments (g I)." []
  (compose! {:kind :ingest}))

(defcommand utkik-stop-ticket "Permanently withdraw the selected ticket's mandate (X)." []
  (let [tid (thread-here)]
    (if (str/starts-with? (str tid) "ticket:")
      (act! :stop-ticket! {:ticket tid :reason "Stopped from Tern"} (str "stopped mandate " tid) (str "stopping mandate " tid "…"))
      (t/message "X: only applies to a ticket thread"))))

(def action-keys
  [["RET" "utkik-ret"] ["O" "utkik-open"] ["." "utkik-pick-recommended"] ["i" "utkik-answer"] ["s" "utkik-send"]
   ["A" "utkik-approve"] ["R" "utkik-read-design"] ["a" "utkik-accept"] ["d" "utkik-defer"] ["x" "utkik-cancel"] ["X" "utkik-stop-ticket"]
   ["D" "utkik-dismiss"] ["c" "utkik-new-thread"] ["C" "utkik-fork"] ["T" "utkik-transcript"] ["f" "utkik-filter"] ["F" "utkik-search"] ["r" "utkik-read"] ["m" "utkik-read"]
   ["M" "utkik-read-all"] ["U" "utkik-unread"] ["u" "utkik-reopen"] ["J" "utkik-jjui"]
   ["n" "utkik-next-decision"] ["p" "utkik-previous-decision"] ["o" "utkik-other-pane"]
   ["M-j" "utkik-page-down"] ["M-k" "utkik-page-up"]
   ["g r" "utkik-inbox-refresh"] ["g m" "utkik-cycle-mode"]
   ["g i" "utkik-ingest"] ["g I" "utkik-ingest-compose"] ["g ?" "utkik-help"] ["S-TAB" "utkik-fold-all"] ["q" "utkik-quit"]])

(def inbox-keys (conj action-keys ["TAB" "utkik-fold"]))

(def list-keys
  (into action-keys [["j" "utkik-threads-next"] ["k" "utkik-threads-previous"] ["<down>" "utkik-threads-next"]
                     ["<up>" "utkik-threads-previous"] ["TAB" "utkik-other-pane"]]))

(def transcript-keys
  (into (vec (remove (comp #{"q" "S-TAB" "g r"} first) action-keys))
        [["q" "utkik-return"] ["TAB" "utkik-transcript-fold"] ["g r" "utkik-transcript-reload"]
         ["[ w" "utkik-transcript-previous-worker"] ["] w" "utkik-transcript-next-worker"]]))

(def compose-keys [["C-n" "utkik-compose-send"] ["C-c C-a" "utkik-compose-attach"] ["C-c C-c" "utkik-compose-keep"] ["C-c C-k" "utkik-compose-discard"]])

(defcommand utkik-help "The utkik keys of this buffer (g?)." []
  (let [ks (cond (current? list-buf) list-keys (current? transcript-buf) transcript-keys :else inbox-keys)
        text (str/join "\n" (cons "utkik keys   q closes"
                                   (for [[k c] (concat ks [["1-9" "utkik-pick-N"]] compose-keys)]
                                     (format "%-8s %-26s %s" k c (first (str/split-lines (:doc (get @t/commands c) "")))))))]
    (show! help-buf text :wrap true :doc (org-doc text) :cursor-line 0 :reset-top? true)
    (push-detail! {:kind :help :buf help-buf :return-focus (focus-now)})))

(defcommand utkik-quit "Close the inbox's views; in the Tern `utkik inbox` started, quit it (q)." []
  (if (standalone?)
    (t/ex! (if (some #(and (:dirty %) (not (:scratch %))) (tern.core/buffers)) "qa" "qa!"))
    (let [over (:detail-stack @inbox)]
      (unlisten!)
      (pair/sync! :utkik nil)
      (swap! inbox #(-> (dissoc % :composing :thread-shown :data :pane-wanted?) (assoc :detail-stack [] :loaded? false)))
      (run! discard! over)
      (doseq [n [list-buf thread-buf compose-buf]] (when-let [h (handle-of n)] (tern.core/kill-buffer! h)))
      (t/ex! "only")
      (tern.core/status! ""))))

(defn bind-keys! []
  (doseq [[k c] inbox-keys] (t/bind! [:buffer thread-buf] k c))
  (doseq [[k c] list-keys] (t/bind! [:buffer list-buf] k c))
  (doseq [[k c] transcript-keys] (t/bind! [:buffer transcript-buf] k c))
  (doseq [n (range 1 10) b [thread-buf list-buf]] (t/bind! [:buffer b] (str n) (str "utkik-pick-" n)))
  (doseq [[k c] compose-keys] (t/bind! [:buffer compose-buf] k c))
  (t/bind! [:buffer help-buf] "q" "utkik-return")
  (t/bind! [:normal] "SPC i" "utkik-inbox" "Utkik inbox")
  (t/bind! [:normal] "SPC o u" "utkik-inbox" "Utkik inbox"))

(defn panes!
  [on]
  (swap! config assoc :panes (boolean on))
  (when-not on (pair/sync! :utkik nil)))

(defn- after-command! []
  (run-deferred!)
  (follow-list!)
  (when (and (:pane-wanted? @inbox) (panes?) (window-of list-buf) (pair/available?))
    (when (nil? @pair/state) (swap! inbox dissoc :pane-wanted?))
    (pair/sync! :utkik (inc (:list-rows @config)))))

(defn init! []
  (bind-keys!)
  (t/add-hook! :pair-closed ::panes (fn [owner] (when (and (= :utkik owner) (frontend?)) (t/ex! "qa!"))))
  (t/add-hook! :after-command ::follow after-command!)
  (t/add-hook! :varv-transcript ::style style-worker!)
  (t/add-hook! :startup ::env start-from-env!)
  (t/add-hook! :quit ::listener unlisten!)
  (control/view-source! :utkik views open-view!))

(t/module! :utkik "Utkik's decision inbox: every source's threads and decision cards, from utkik serve." init!)
