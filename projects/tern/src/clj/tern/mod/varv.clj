(ns tern.mod.varv
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [tern.api :as t :refer [defcommand]]
            [tern.varv.view :as v]
            [tern.doc :as doc]
            [tern.design :as design]
            [tern.varv.md :as md]
            [tern.control :as control]
            [tern.pair :as pair]
            [tern.utkik.client :as utkik-client]))

(declare listener transcript-keys! open-worker! draw-list! draw-map! refresh! compose! composer! close-composer! compose-buf goto! select! close-transcript! jump! tell-selection! redraw! other-pane! ensure-detail! here layout-three-col! col-move!)

(defn varv-src
  []
  (or (System/getenv "TERN_VARV_SRC") (System/getenv "TERN_BBH_SRC")
      (let [bin (some #(let [f (java.io.File. (str % "/varv"))] (when (.exists f) f))
                      (concat (str/split (or (System/getenv "PATH") "") #":")
                              [(str (System/getenv "HOME") "/.local/bin")]))
            real (some-> bin .toPath .toRealPath .toFile)]
        (some-> real .getParentFile .getParentFile (java.io.File. "build/varv/src") str))
      (throw (ex-info "varv's source not found: set TERN_VARV_SRC, or put varv on PATH" {}))))

(defn- app-dir
  [base]
  (let [new (java.io.File. (str base "/varv")) old (java.io.File. (str base "/bbh"))]
    (str (if (and (not (.exists new)) (.exists old)) old new))))

(defonce loaded (atom false))

(defn load-varv! []
  (locking loaded
    (when-not @loaded
      ((requiring-resolve 'babashka.classpath/add-classpath) (varv-src))
      (require 'varv.super.pane 'varv.super.client)
      (reset! loaded true))))

(defn pane
  [s]
  (load-varv!)
  (requiring-resolve (symbol "varv.super.pane" (name s))))

(defn call!
  [request]
  (load-varv!)
  (let [{:keys [ok error message data]} ((requiring-resolve 'varv.super.client/call!) request)]
    (if error
      (throw (ex-info (str (name error) (when message (str ": " message))) (assoc data :error error)))
      ok)))

(defn async!
  ([f] (async! f (fn [_])))
  ([f done] (async! f done nil))
  ([f done failed]
   (future
     (try (let [r (f)] (t/post! #(done r)))
          (catch Throwable e
            (t/post! #(do (when failed (failed e))
                          (t/error-message (str "varv: " (or (ex-message e) e))))))))))

(defn act!
  [f & [msg]]
  (async! f (fn [r] (when msg (t/message (if (fn? msg) (msg r) msg))) ((resolve 'tern.mod.varv/refresh!)))))

(defn handle-of [name] (:handle (some #(when (= name (:name %)) %) (tern.core/buffers))))

(defn window-of
  [name]
  (when-let [h (handle-of name)] (some #(when (= h (:buffer %)) %) (tern.core/windows))))

(defn current? [name] (= name (:name (t/buffer))))

(defn in-window
  [w f]
  (let [back (tern.core/window)]
    (tern.core/select-window! (:index w) :raw)
    (try (f) (finally (tern.core/select-window! back :raw)))))

(def glass-style
  "nostatus noeob glass noecho")

(defn glass!
  [& {:keys [cursor]}]
  (t/ex! (str "setlocal " glass-style (if cursor " cursor nocursorline" " nocursor cursorline"))))

(defn- buf-text
  [name]
  (cond (current? name) (tern.core/text 0 (tern.core/buf-len))
        (window-of name) (in-window (window-of name) #(tern.core/text 0 (tern.core/buf-len)))))

(defn show!
  [name text lang & {:keys [wrap glass doc]}]
  (if-let [h (handle-of name)]
    (when (not= text (buf-text name))
      (tern.core/set-text! h text))
    (do (tern.core/scratch! name text)
        (tern.core/readonly! true)
        (tern.core/set-lang! lang)
        (when wrap (t/wrap! true :local))
        (when glass (glass!))))
  (tern.core/set-doc! (handle-of name) doc)
  (handle-of name))

(defn display!
  [name]
  (tern.core/show-buffer! (handle-of name)))

(defn cursor-line
  [name]
  (if (current? name)
    (first (tern.core/line-col))
    (if-let [w (window-of name)] (in-window w #(first (tern.core/line-col))) 0)))

(defn goto-line!
  [name l]
  (let [f #(tern.core/set-cursor! (tern.core/pos l 0))]
    (if (or (current? name) (nil? (window-of name))) (f) (in-window (window-of name) f))))

(defn line-text [l] (tern.core/line-text l))

(def map-buf "*varv map*")
(def list-buf "*varv threads*")
(def thread-buf "*varv thread*")
(def outline-buf "*varv inbox*")
(def transcript-buf "*varv transcript*")

(defonce config
  (atom {:list-rows 10 :map-cols 30 :three-col-min-cols 110 :panes (not= "0" (System/getenv "TERN_VARV_PANES"))}))

(defonce inbox
  (atom {:view :split
         :folds nil
         :seen-keys #{}
         :selected nil
         :detail-mode :thread
         :selected-goal nil
         :selected-entry nil
         :map-targets []
         :queue-entries []
         :show-archived false
         :show-loose false
         :sync-status :idle
         :progress {}
         :details {}
         :threads-by-id {}
         :loaded? false}))

(defn- thread-stamp [t]
  [(:updated-at t) (:milestone-seq t) (:execution t) (:worker t) (:final-from t) (:asks-version t) (:draft t)])

(defn- index-threads [{:keys [sections]}]
  (into {}
        (for [{:keys [section threads]} sections
              {:keys [id worker history] :as t} threads]
          [id {:section section :row t :latest (or worker (last history)) :stamp (thread-stamp t)}])))

(defn rows
  [{:keys [sections]}]
  (load-varv!)
  (let [unread? (requiring-resolve 'varv.super.model/unread?)]
    (for [{:keys [section threads]} sections
          {:keys [id title status asks followups updated-at worker history] :as t} threads]
      {:id id :title title :status status :asks asks :followups followups :section section :worker worker
       :latest (or worker (last history))
       :unseen (boolean (unread? t))
       :updated-at updated-at})))

(defn age [iso]
  (when iso
    (let [s (quot (- (System/currentTimeMillis) (.toEpochMilli (java.time.Instant/parse iso))) 1000)]
      (cond (< s 60) "now" (< s 3600) (str (quot s 60) "m") (< s 86400) (str (quot s 3600) "h") :else (str (quot s 86400) "d")))))

(defn- stale-names
  []
  ((requiring-resolve 'varv.version/stale) ((requiring-resolve 'varv.super.client/data-dir))))

(defn fetch
  []
  (let [{:keys [view held]} @inbox
        outline? (= :outline view)
        want-queue? (or (= :three-col view) (boolean (window-of map-buf)))
        s (call! {:command :sections :args (cond-> {:final (if outline? :full :none)}
                                             want-queue? (assoc :include-queue true)
                                             (seq held) (assoc :shown held))})
        stale (stale-names)]
    {:sections s
     :header ((pane 'header) s stale)
     :lines (when outline? (vec (str/split-lines ((pane 'org-view) s))))}))

(defn- format-progress [id events]
  (vec (for [l ((pane 'split-progress) id events 8)
             :let [[_ time kind text] (str/split (subs l (count "#+progress: ")) #"\t" 4)]]
         {:time time :kind kind :text text})))

(defn fetch-progress [id]
  (when id
    (format-progress id (call! {:command :events :args {:thread id}}))))

(defn fetch-detail
  [id]
  (when id
    (let [t (call! {:command :thread :args {:id id :events true}})
          events (:events t)
          progress (if (some? events) (format-progress id events) (fetch-progress id))]
      {:id id :final (:final t) :final-from (:final-from t) :progress progress
       :asks (:asks t)
       :gates (:gates t) :unmet-after (:unmet-after t) :unmet-after-labels (:unmet-after-labels t)
       :blocks (:blocks t) :blocks-labels (:blocks-labels t)
       :goal (:goal t) :item-key (:item-key t) :goal-title (:goal-title t)})))

(defn text-cols-of
  [w]
  (let [gutter (+ (if (tern.core/option "signcolumn") 2 0)
                  (if (or (tern.core/option "number") (tern.core/option "relativenumber")) 5 0))]
    (max 20 (min 86 (- w gutter 1)))))

(defn text-cols
  []
  (text-cols-of (or (some #(some-> (window-of %) :w) [thread-buf outline-buf]) (apply max 81 (map :w (tern.core/windows))))))

(defn- with-markdown
  [st cols rendered]
  (assoc st :lines rendered :cols cols))

(defn- with-default-folds-for
  [st lines]
  (if (seq lines)
    (let [keys (set (map :key (v/outline lines)))
          new (remove (:seen-keys st) keys)
          defaults (when (seq new) (v/default-folds lines (boolean (#{:split :three-col} (:view st)))))]
      (if (seq new)
        (-> st
            (update :folds #(into (or % #{}) (filter defaults new)))
            (update :seen-keys into new))
        st))
    st))

(defn- with-default-folds
  [{:keys [lines] :as st}]
  (with-default-folds-for st lines))

(defn- merged-thread-row
  [{:keys [threads-by-id details]} id]
  (when-let [{:keys [section row latest]} (get threads-by-id id)]
    (let [d (get details id)
          ask-ds (into {} (keep #(when (:diff-stat %) [(:id %) (:diff-stat %)]) (:asks d)))
          row (cond-> row
                (seq ask-ds) (update :asks (fn [as] (mapv #(if-let [ds (get ask-ds (:id %))] (assoc % :diff-stat ds) %) as)))
                (:gates d) (assoc :gates (:gates d))
                (:unmet-after d) (assoc :unmet-after (:unmet-after d))
                (:unmet-after-labels d) (assoc :unmet-after-labels (:unmet-after-labels d))
                (:blocks d) (assoc :blocks (:blocks d))
                (:blocks-labels d) (assoc :blocks-labels (:blocks-labels d))
                (:goal d) (assoc :goal (:goal d))
                (:item-key d) (assoc :item-key (:item-key d))
                (:goal-title d) (assoc :goal-title (:goal-title d)))
          merged (cond
                   (string? (:final row)) row
                   (:loaded? d) (if-not (str/blank? (:final d))
                                  (assoc row :final (:final d) :final-from (or (:final-from d) (:final-from row)))
                                  (dissoc row :final :final-preview :final-from))
                   (or (:final-from row) (:final-preview row)) (assoc row :final :loading)
                   :else row)]
      {:section section :row merged :latest latest})))

(defn- thread-page-data
  [{:keys [lines progress loaded? cols detail-mode selected-goal selected-entry sections] :as st} id]
  (let [c (or cols (text-cols))
        q (:queue sections)]
    (cond
      (= :fold detail-mode)
      (let [msg (or (:fold-hint st) "Press RET to expand or collapse.")]
        {:lines [msg] :items [{:start 0 :end 1 :kind :prose :depth 0 :indent 0 :s [msg ""]}]})

      (= :goal detail-mode)
      (let [g (some #(when (= selected-goal (:id %)) %) (:goals q))]
        (v/goal-doc-page g c))

      (and (= :plan detail-mode) selected-entry)
      (v/plan-doc-page (or (:item selected-entry) selected-entry) c)

      (and (= :ready detail-mode) selected-entry)
      (v/ready-doc-page selected-entry c)

      (nil? id)
      (let [msg (if loaded? (or (:calm-line q) "No threads") "Loading…")]
        {:lines [msg] :items [{:start 0 :end 1 :kind :prose :depth 0 :indent 0 :s [msg ""]}]})

      :else
      (if-let [{:keys [section row latest]} (merged-thread-row st id)]
        (let [latest (or latest (:latest (some #(when (= id (:id %)) %) (rows sections))))]
          (v/thread-doc-page {:section section
                              :row row
                              :progress (get progress id)
                              :latest latest
                              :age (age (:updated-at row))}
                             c))
        (let [sub (or (when (seq lines) (v/subtree lines id))
                      (when-not loaded? [(str "* LOADING " id) "   …"])
                      [(str "* GONE " id)])
              tl (v/wrap-thread (v/thread-page sub {:progress (get progress id)}) c)]
          {:lines tl :items nil})))))

(defn thread-lines
  [st id]
  (:lines (thread-page-data st id)))

(defn header-status
  [header]
  (-> (first (str/split (str header) #"   " 2)) (str/replace #"^varv inbox( · )?" "") str/trim))

(defn- place
  [lines src l]
  (when-let [i (get src l)]
    (let [h (last (filter #(<= (:line %) i) (v/outline lines)))]
      {:key (:key h) :off (- i (:line h 0))})))

(defn- land
  [lines src {:keys [key off]}]
  (if-let [h (some #(when (= key (:key %)) %) (v/outline lines))]
    (let [target (+ (:line h) off)]
      (or (some (fn [[vl s]] (when (>= s target) vl)) (map-indexed vector src))
          (max 0 (dec (count src)))))
    0))

(defn draw-thread!
  []
  (let [{:keys [selected] :as st} @inbox
        {tl :lines items :items} (thread-page-data st selected)
        st' (if (and selected (nil? (:lines st))) (with-default-folds-for st tl) st)
        folds (:folds st')
        {vl :lines src :src} (v/fold-view tl folds)
        before (when (= selected (:thread-shown st)) (place (:thread-lines st) (:thread-src st) (cursor-line thread-buf)))
        doc-blocks (if items
                     (doc/thread-blocks items vl src)
                     (doc/org-blocks vl (when-let [from (:origins (meta tl))] (mapv from src))))]
    (swap! inbox (fn [cur]
                   (-> (if (and selected (nil? (:lines cur))) (with-default-folds-for cur tl) cur)
                       (assoc :thread-lines tl :thread-src src :thread-view vl :thread-shown selected))))
    (when (or (window-of thread-buf) (current? thread-buf))
      (show! thread-buf (str/join "\n" vl) "org" :wrap true :glass true :doc doc-blocks)
      (goto-line! thread-buf (if before
                               (land tl src before)
                               (or (some (fn [[i l]] (when (re-find #"^\*\* [af]\d+" l) i)) (map-indexed vector vl)) 0))))))

(defn draw-map! []
  (when (or (window-of map-buf) (current? map-buf))
    (let [{:keys [sections selected-goal loaded?]} @inbox
          w (or (some-> (window-of map-buf) :w) (:map-cols @config) 26)
          q (:queue sections)
          {:keys [lines targets] doc-rows :doc}
          (if (and (not loaded?) (nil? q))
            {:lines ["MAP" "Loading…"] :targets [nil nil] :doc nil}
            (v/map-lines (or q {:goals [] :counts {} :desk {:status :idle}}) selected-goal (max 20 (- w 2))))]
      (swap! inbox assoc :map-targets (vec targets))
      (show! map-buf (str/join "\n" lines) "org" :glass true :doc (when doc-rows (doc/list-blocks doc-rows))))))

(defn draw-list! []
  (let [{:keys [sections selected selected-entry detail-mode show-archived show-loose loaded?]} @inbox
        w (or (some-> (window-of list-buf) :w) 60)
        q (:queue sections)
        use-queue? (and q (or (window-of map-buf) (= :three-col (:view @inbox))))
        {:keys [lines ids entries] rows :doc}
        (cond
          (and (not loaded?) (nil? sections)) {:lines ["Loading…"] :ids [nil] :entries [nil]}
          use-queue?
          (let [all-rows (map #(assoc % :age (or (age (:updated-at %)) "")) (rows sections))
                archived (filter #(= :archived (:section %)) all-rows)
                loose (filter #(= :quiet (:section %)) all-rows)]
            (v/queue-lines q (max 34 (- w 2)) {:age-fn age
                                               :show-archived show-archived :archived-rows archived
                                               :show-loose show-loose :loose-rows loose}))
          :else
          (assoc (v/list-lines (map #(assoc % :age (or (age (:updated-at %)) "")) (rows sections)) (max 30 (- w 2)) show-archived)
                 :entries nil))
        target-id (if (#{:plan :ready} detail-mode) (:id selected-entry) selected)]
    (swap! inbox assoc :list-ids (vec ids) :queue-entries (vec (or entries (repeat (count ids) nil))))
    (show! list-buf (str/join "\n" lines) "org" :glass true :doc (when rows (doc/list-blocks rows)))
    (when target-id
      (when-let [i (some (fn [[i id]] (when (= id target-id) i)) (map-indexed vector ids))]
        (when (not= i (cursor-line list-buf)) (goto-line! list-buf i))))))

(defn draw-outline! []
  (let [{:keys [lines folds loaded?] :as st} @inbox
        lines (or lines (if loaded? ["No threads"] ["Loading…"]))
        {vl :lines src :src} (v/fold-view lines folds)
        before (when (:outline-src st) (place (:outline-lines st) (:outline-src st) (cursor-line outline-buf)))]
    (swap! inbox assoc :outline-lines lines :outline-src src :outline-view vl)
    (show! outline-buf (str/join "\n" vl) "org" :wrap true :glass true :doc (doc/org-blocks vl))
    (when before (goto-line! outline-buf (land lines src before)))))

(defn badge! []
  (let [{:keys [sections sync-status]} @inbox
        q (:queue sections)]
    (if-let [{:keys [needs-you running ready]} (:counts q)]
      (let [conn (case sync-status
                   :live "● live"
                   :offline "✖ offline"
                   "○ stale")]
        (tern.core/status! (format "varv %d need you · %d running · %d ready %s" needs-you running ready conn)))
      (let [n (get sections :badge 0)]
        (tern.core/status! (if (pos? n) (str "varv ● " n) ""))))))

(defn redraw! []
  (badge!)
  (when (or (window-of map-buf) (current? map-buf)) (draw-map!))
  (when (or (window-of outline-buf) (current? outline-buf)) (draw-outline!))
  (when (or (window-of list-buf) (current? list-buf)) (draw-list!))
  (when (or (window-of thread-buf) (current? thread-buf)) (draw-thread!)))

(defn rewrap!
  ([]
   (let [st @inbox
         cols (second (tern.core/size))
         min-cols (or (:three-col-min-cols @config) 110)]
     (if (and (= :split (:view st))
              (>= cols min-cols)
              (nil? (window-of map-buf))
              (or (window-of thread-buf) (window-of list-buf)))
       (do (swap! inbox assoc :view :three-col)
           (layout-three-col!)
           (redraw!)
           (refresh!))
       (when (or (window-of thread-buf) (window-of outline-buf)) (rewrap! (text-cols))))))
  ([cols]
   (let [{raw :raw-lines :as st} @inbox]
     (cond
       (and (nil? raw) (not= cols (:cols st)))
       (do (swap! inbox assoc :cols cols)
           (when (or (window-of thread-buf) (current? thread-buf)) (draw-thread!)))

       (and raw (not= cols (:cols st)) (not (:wrapping st)))
       (do (swap! inbox assoc :wrapping cols)
           (future
             (let [r (try (md/render raw cols) (catch Throwable e e))]
               (t/post! (fn []
                          (swap! inbox dissoc :wrapping)
                          (cond (instance? InterruptedException r) nil
                                (instance? Throwable r) (do (swap! inbox assoc :cols cols)
                                                            (t/error-message (str "varv: wrap: " (or (ex-message r) r))))
                                (identical? raw (:raw-lines @inbox))
                                (do (swap! inbox #(with-default-folds (with-markdown % cols r)))
                                    (redraw!))))))))))))

(defn- shown-ids
  [st]
  (vec (for [r (rows (:sections st)) :when (or (:show-archived st) (not= :archived (:section r)))] (:id r))))

(defn- waiting-ids-of [st]
  (vec (for [r (rows (:sections st)) :when (or (= :on-you (:status r)) (seq (:asks r)))] (:id r))))

(defonce ^:private refreshing
  (atom :idle))

(defonce ^:private fetches
  (atom 0))

(defn- selection
  [st st' gen]
  (let [now (shown-ids st')
        {:keys [pos] anchor-gen :gen} (:anchor st)]
    (or (some #{(:thread (:jump st))} now)
        (when (and pos (< (or anchor-gen 0) gen) (seq now)) (get now (min pos (dec (count now)))))
        (v/choose (:selected st) (shown-ids st) now (set (waiting-ids-of st'))))))

(defn- detail-needed?
  [{:keys [raw-lines details progress threads-by-id]} id]
  (when id
    (if (nil? raw-lines)
      (let [d (get details id)
            stamp (get-in threads-by-id [id :stamp])]
        (or (nil? d) (not (:loaded? d)) (:stale? d) (and stamp (not= stamp (:stamp d))) (nil? (get progress id))))
      (nil? (get progress id)))))

(defn- mark-stale-details
  [details by-id]
  (into {}
        (for [[id d] details
              :let [stamp (get-in by-id [id :stamp])]
              :when stamp]
          [id (if (= stamp (:stamp d)) d (assoc d :stale? true))])))

(defn- store-detail!
  [id {:keys [final final-from progress asks gates unmet-after unmet-after-labels blocks blocks-labels goal item-key goal-title]} stamp]
  (swap! inbox (fn [st]
                 (let [stamp (or stamp (get-in st [:threads-by-id id :stamp]))]
                   (cond-> st
                     (some? progress) (assoc-in [:progress id] progress)
                     (nil? (:raw-lines st))
                     (assoc-in [:details id] {:final final :final-from final-from :stamp stamp
                                              :asks asks :gates gates
                                              :unmet-after unmet-after :unmet-after-labels unmet-after-labels
                                              :blocks blocks :blocks-labels blocks-labels
                                              :goal goal :item-key item-key :goal-title goal-title
                                              :loaded? true :stale? false})))))
  (when (= id (:selected @inbox))
    (draw-thread!)))

(defonce ^:private detail-loader
  (atom {:running false :wanted nil}))

(defn- neighbor-to-prefetch
  [{:keys [raw-lines selected list-ids] :as st}]
  (when (and (nil? raw-lines) selected (seq list-ids))
    (when-let [i (some (fn [[idx x]] (when (= x selected) idx)) (map-indexed vector list-ids))]
      (let [next-id (some #(when (string? %) %) (subvec list-ids (inc i)))
            prev-id (some #(when (string? %) %) (rseq (subvec list-ids 0 i)))]
        (some #(when (and % (detail-needed? st %)) %) [next-id prev-id])))))

(defn- run-detail-loader! []
  (when-let [id (let [st @inbox
                      {:keys [running wanted]} @detail-loader]
                  (when-not running
                    (or (when wanted (swap! detail-loader assoc :running true :wanted nil) wanted)
                        (when-let [p (neighbor-to-prefetch st)]
                          (swap! detail-loader assoc :running true)
                          p))))]
    (let [st @inbox
          split? (nil? (:raw-lines st))
          stamp (get-in st [:threads-by-id id :stamp])]
      (async! (fn []
                (if split?
                  (fetch-detail id)
                  {:id id :progress (fetch-progress id)}))
              (fn [d]
                (swap! detail-loader assoc :running false)
                (when d (store-detail! id d stamp))
                (run-detail-loader!))
              (fn [_]
                (swap! detail-loader assoc :running false)
                (when (:wanted @detail-loader) (run-detail-loader!)))))))

(defn ensure-detail!
  [id & {:keys [force]}]
  (when (and id (or force (detail-needed? @inbox id)))
    (swap! detail-loader assoc :wanted id)
    (run-detail-loader!)))

(defn refresh!
  []
  (if (not= :idle @refreshing)
    (reset! refreshing :again)
    (do (reset! refreshing :running)
        (async! (let [gen (swap! fetches inc)
                      cols (text-cols)
                      sel0 (:selected @inbox)]
                  (fn []
                    (try
                      (let [r (fetch)
                            ls (:lines r)
                            by-id (index-threads (:sections r))
                            stamp0 (get-in by-id [sel0 :stamp])]
                        (if (some? ls)
                          (assoc r ::gen gen ::cols cols ::by-id by-id
                                 ::rendered (md/render ls cols)
                                 ::progress-id sel0
                                 ::progress (when sel0 (fetch-progress sel0)))
                          (assoc r ::gen gen ::cols cols ::by-id by-id
                                 ::detail-id sel0 ::detail-stamp stamp0
                                 ::detail (when (and sel0 (get by-id sel0)) (fetch-detail sel0)))))
                      (catch Throwable e {::failed e}))))
                (fn [{::keys [failed gen cols rendered by-id progress-id progress detail-id detail detail-stamp] :as r}]
                  (let [again (= :again @refreshing)
                        release (volatile! false)]
                    (reset! refreshing :idle)
                    (if failed
                      (do (swap! inbox assoc :sync-status :offline)
                          (badge!)
                          (t/error-message (str "varv: " (or (ex-message failed) failed))))
                      (do
                        (swap! inbox assoc :sync-status (if @listener :live :stale))
                        (when (current? list-buf)
                          (let [{:keys [thread]} (here)]
                            (when (and thread (not= thread (:selected @inbox)))
                              (swap! inbox #(-> % (assoc :selected thread) (dissoc :anchor))))))
                        (let [was (:selected @inbox)
                              ls (:lines r)]
                          (swap! inbox
                                 (fn [st]
                                   (let [base (-> (merge st (dissoc r ::failed ::gen ::cols ::rendered ::by-id
                                                                    ::progress-id ::progress ::detail-id ::detail ::detail-stamp :lines))
                                                  (assoc :raw-lines ls :threads-by-id by-id :loaded? true)
                                                  (update :details mark-stale-details by-id))
                                         st' (if (some? ls)
                                               (with-default-folds (with-markdown base cols rendered))
                                               (assoc base :lines nil :cols cols))
                                         st' (cond-> st'
                                               (and progress-id (some? progress))
                                               (assoc-in [:progress progress-id] progress)
                                               (and detail-id detail)
                                               (-> (assoc-in [:details detail-id]
                                                             {:final (:final detail) :final-from (:final-from detail)
                                                              :asks (:asks detail) :gates (:gates detail)
                                                              :unmet-after (:unmet-after detail)
                                                              :unmet-after-labels (:unmet-after-labels detail)
                                                              :blocks (:blocks detail)
                                                              :blocks-labels (:blocks-labels detail)
                                                              :goal (:goal detail) :item-key (:item-key detail)
                                                              :goal-title (:goal-title detail)
                                                              :stamp (or detail-stamp (get-in by-id [detail-id :stamp]))
                                                              :loaded? true :stale? false})
                                                   (cond-> (some? (:progress detail)) (assoc-in [:progress detail-id] (:progress detail)))))
                                         sel (selection st st' gen)]
                                     (cond-> (assoc st' :selected sel)
                                       (some-> (:anchor st) :gen (< gen)) (dissoc :anchor)))))
                          (when (and (:transcript @inbox) (= :split (:view @inbox)) (not= (:selected @inbox) (:thread (:transcript @inbox))))
                            (close-transcript!))
                          (redraw!)
                          (let [now (:selected @inbox)]
                            (when (and now (or (not= now was) (detail-needed? @inbox now)))
                              (ensure-detail! now)))
                          (jump! again)
                          (when (and (:held @inbox) (pos? (get-in @inbox [:sections :fresh] 0)))
                            (swap! inbox dissoc :held)
                            (vreset! release true)))))
                    (when (or again @release) (refresh!))))))))

(defonce listener (atom nil))

(defn- state-dir []
  (str (app-dir (or (System/getenv "XDG_STATE_HOME") (str (System/getenv "HOME") "/.local/state"))) "/tern"))

(defn- tty []
  (try (str (.toRealPath (.toPath (java.io.File. "/proc/self/fd/0")) (make-array java.nio.file.LinkOption 0)))
       (catch Throwable _ nil)))

(defn- on-push [body]
  (let [[verb a b] (str/split (str/trim body) #"\s+")]
    (case verb
      "goto" (t/post! #(goto! a b))
      (t/post! refresh!))))

(defn listen!
  []
  (when-not @listener
    (load-varv!)
    (let [server (java.net.ServerSocket. 0 50 (java.net.InetAddress/getByName "127.0.0.1"))
          port (.getLocalPort server)]
      (reset! listener server)
      ((requiring-resolve 'varv.super.client/register-view!) ((requiring-resolve 'varv.super.client/super-dir)) port)
      (let [d (java.io.File. (state-dir))]
        (.mkdirs d)
        (spit (java.io.File. d (str port)) (pr-str {:port port :tty (tty)})))
      (future
        (loop []
          (when-let [c (try (.accept server) (catch Throwable _ nil))]
            (try (let [in (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream c) "UTF-8"))
                       head (loop [ls []] (let [l (.readLine in)] (if (or (nil? l) (= "" l)) ls (recur (conj ls l)))))
                       n (or (some #(some-> (re-find #"(?i)^content-length:\s*(\d+)" %) second parse-long) head) 0)
                       buf (char-array n)]
                   (loop [k 0] (when (< k n) (let [r (.read in buf k (- n k))] (when (pos? r) (recur (+ k r))))))
                   (on-push (String. buf)))
                 (catch Throwable _ nil)
                 (finally (try (.close c) (catch Throwable _ nil))))
            (recur)))))))

(defn unlisten! []
  (when-let [s @listener]
    (try (.close s) (catch Throwable _ nil))
    (.delete (java.io.File. (state-dir) (str (.getLocalPort s))))
    (reset! listener nil)))

(defn here
  []
  (let [n (:name (t/buffer))
        [l _] (tern.core/line-col)
        st @inbox]
    (cond
      (= n map-buf)
      (let [tgt (get (:map-targets st) l)]
        (cond-> {:map-target tgt}
          (= :goal (:kind tgt)) (assoc :goal (:id tgt))
          (= :item (:kind tgt)) (assoc :thread (:thread tgt) :goal (:goal tgt) :followup (when (str/starts-with? (str (:id tgt)) "f") (:id tgt)))))

      (= n list-buf)
      (let [id (get (:list-ids st) l)
            entry (get (:queue-entries st) l)]
        (cond-> {:thread (when (and (string? id) (str/starts-with? id "T")) id)
                 :row id
                 :entry entry}
          (= :plan (:kind entry)) (assoc :plan (:id entry))
          (= :ready (:kind entry)) (assoc :followup (:id entry))
          (:ask entry) (assoc :ask (:ask entry))
          (:goal entry) (assoc :goal (:goal entry))))

      (= n thread-buf)
      (let [i (get (:thread-src st) l)
            tl (:thread-lines st)
            entry (:selected-entry st)]
        (cond-> {:thread (:selected st)
                 :ask (when i (v/ask-at tl i))
                 :followup (or (when i (v/followup-at tl i)) (when (= :ready (:kind entry)) (:id entry)))
                 :line (when i (get tl i))
                 :key (when i (v/key-at tl i))
                 :entry entry}
          (= :plan (:kind entry)) (assoc :plan (:id entry))
          (:selected-goal st) (assoc :goal (:selected-goal st))))

      (= n outline-buf)
      (let [i (get (:outline-src st) l)
            ls (:lines st)]
        {:thread (when i (v/thread-at ls i)) :ask (when i (v/ask-at ls i)) :followup (when i (v/followup-at ls i)) :line (when i (get ls i)) :key (when i (v/key-at ls i))})

      (= n transcript-buf) {:thread (:thread (:transcript st))}
      :else {})))

(defn thread-here [] (or (:thread (here)) (throw (ex-info "no thread here" {}))))

(defonce last-selected (atom nil))

(defonce ^:private tell-state (atom {:running false :wanted nil}))

(defn- flush-selection! []
  (when-let [[thread ask extra] (let [{:keys [running wanted]} @tell-state]
                                  (when (and (not running) wanted)
                                    (swap! tell-state assoc :running true :wanted nil)
                                    wanted))]
    (async! #((pane 'select!) thread ask extra)
            (fn [_] (swap! tell-state assoc :running false) (flush-selection!))
            (fn [_] (swap! tell-state assoc :running false) (flush-selection!)))))

(defn tell-selection!
  []
  (when (#{map-buf list-buf thread-buf outline-buf} (:name (t/buffer)))
    (let [{:keys [thread ask goal entry]} (here)
          worker (or (:worker entry) (get-in @inbox [:threads-by-id thread :row :worker]))
          kind (cond ask :ask
                     (= :goal (:detail-mode @inbox)) :goal
                     (and thread worker) :worker
                     thread :thread
                     goal :goal
                     :else :desk)
          extra (cond-> {:kind kind}
                  goal (assoc :goal goal)
                  worker (assoc :worker worker))
          sel [thread ask extra]]
      (when (and (or thread goal) (not= sel @last-selected))
        (reset! last-selected sel)
        (swap! tell-state assoc :wanted sel)
        (flush-selection!)))))

(defn detail-window []
  (or (window-of transcript-buf) (window-of thread-buf)))

(defonce transcripts (atom {}))

(defn forget-transcript! [name] (swap! transcripts dissoc name))

(defn close-transcript!
  []
  (when-let [{:keys [back]} (:transcript @inbox)]
    (swap! inbox dissoc :transcript)
    (forget-transcript! transcript-buf)
    (when-let [h (handle-of transcript-buf)]
      (when-let [w (and (handle-of back) (window-of transcript-buf))] (in-window w #(display! back)))
      (tern.core/kill-buffer! h))))

(defn select!
  [id]
  (when (not= id (:thread (:transcript @inbox))) (close-transcript!))
  (swap! inbox #(-> % (assoc :selected id :detail-mode :thread :selected-entry nil) (dissoc :anchor)))
  (when-let [ids (and (window-of list-buf) (:list-ids @inbox))]
    (when-let [i (some (fn [[idx x]] (when (= x id) idx)) (map-indexed vector ids))]
      (when (not= i (cursor-line list-buf))
        (goto-line! list-buf i))))
  (draw-thread!)
  (ensure-detail! id))

(defn- activate-list-entry!
  [row-id entry]
  (let [prev-goal (:selected-goal @inbox)
        next-goal (or (:goal entry)
                      (get-in @inbox [:threads-by-id row-id :row :goal])
                      prev-goal)]
    (cond
      (= :plan (:kind entry))
      (do (swap! inbox assoc :detail-mode :plan :selected-entry entry :selected-goal next-goal)
          (when (not= prev-goal next-goal) (draw-map!))
          (draw-thread!))

      (= :ready (:kind entry))
      (do (swap! inbox assoc :detail-mode :ready :selected-entry entry :selected-goal next-goal)
          (when (not= prev-goal next-goal) (draw-map!))
          (draw-thread!))

      (= :loose row-id)
      (do (swap! inbox assoc :detail-mode :fold :selected-entry nil
                 :fold-hint "Loose / quiet threads — press RET to expand or collapse.")
          (draw-thread!))

      (= :archived row-id)
      (do (swap! inbox assoc :detail-mode :fold :selected-entry nil
                 :fold-hint "Archived threads — press RET to expand or collapse.")
          (draw-thread!))

      (and (string? row-id) (str/starts-with? row-id "T"))
      (do (swap! inbox assoc :selected-entry entry :selected-goal next-goal)
          (when (not= prev-goal next-goal) (draw-map!))
          (select! row-id)))))

(defn follow-list!
  []
  (cond
    (current? list-buf)
    (let [[l _] (tern.core/line-col)
          st @inbox]
      (when (not= l (:last-list-line st))
        (swap! inbox assoc :last-list-line l)
        (let [{:keys [row entry]} (here)]
          (when (or entry (and (string? row) (str/starts-with? row "T")))
            (activate-list-entry! row entry)))))

    (current? map-buf)
    (let [[l _] (tern.core/line-col)
          st @inbox]
      (when (not= l (:last-map-line st))
        (swap! inbox assoc :last-map-line l)
        (let [{:keys [map-target]} (here)]
          (case (:kind map-target)
            :goal (when (or (not= :goal (:detail-mode st)) (not= (:id map-target) (:selected-goal st)))
                    (swap! inbox assoc :detail-mode :goal :selected-goal (:id map-target))
                    (draw-map!)
                    (draw-thread!))
            :item (cond
                    (:thread map-target)
                    (when (or (not= (:thread map-target) (:selected st)) (not= :thread (:detail-mode st)))
                      (select! (:thread map-target)))
                    :else
                    (let [ready-it (some #(when (= (:id map-target) (:id %)) %) (get-in st [:sections :queue :ready]))]
                      (when ready-it
                        (swap! inbox assoc :detail-mode :ready :selected-entry ready-it :selected-goal (:goal map-target))
                        (draw-thread!))))
            nil))))))

(defn- stacked
  []
  (let [ws (tern.core/windows)]
    (when (= 2 (count ws))
      (let [[a b] (sort-by :y ws)]
        (when (and (= (:x a) (:x b)) (= (:w a) (:w b))) [a b])))))

(defn two-panes!
  [top bottom]
  (if-let [[a b] (stacked)]
    (do (tern.core/select-window! (:index a))
        (display! top)
        (tern.core/select-window! (:index b))
        (display! bottom))
    (do (t/ex! "only")
        (display! top)
        (tern.core/split-below! (:list-rows @config))
        (display! bottom))))

(defn layout-split!
  []
  (when-not (handle-of thread-buf) (show! thread-buf "" "org" :wrap true :glass true))
  (when-not (handle-of list-buf) (show! list-buf "" "org" :glass true))
  (two-panes! thread-buf list-buf))

(defn layout-three-col!
  "Three-column Agent Page layout: MAP on left | QUEUE in middle (focus starts
  here) | DETAIL / GOAL on right."
  []
  (when-not (handle-of map-buf) (show! map-buf "" "org" :glass true))
  (when-not (handle-of list-buf) (show! list-buf "" "org" :glass true))
  (when-not (handle-of thread-buf) (show! thread-buf "" "org" :wrap true :glass true))
  (t/ex! "only")
  (display! thread-buf)
  (t/ex! "vsplit")
  (display! list-buf)
  (tern.core/split-left-edge! (or (:map-cols @config) 26))
  (display! map-buf)
  ;; Focus starts in the middle column (QUEUE).
  (when-let [w (window-of list-buf)]
    (tern.core/select-window! (:index w))))

(defcommand varv-agent-page "Open the 3-column varv Agent Page (MAP | QUEUE | DETAIL)." []
  (listen!)
  (close-transcript!)
  (swap! inbox dissoc :held)
  (swap! inbox assoc :view :three-col)
  (layout-three-col!)
  (redraw!)
  (refresh!))

(defcommand varv-inbox "varv's Inbox: 3-column Agent Page on wide panes, else split (gv toggles outline)." []
  (listen!)
  (close-transcript!)
  (swap! inbox dissoc :held)
  (let [cols (second (tern.core/size))
        view (:view @inbox)
        min-cols (or (:three-col-min-cols @config) 110)]
    (cond
      (= :outline view)
      (do (t/ex! "only") (show! outline-buf "" "org" :wrap true :glass true) (display! outline-buf))

      (or (= :three-col view) (and (= :split view) (>= cols min-cols)))
      (do (swap! inbox assoc :view :three-col)
          (layout-three-col!))

      :else
      (layout-split!)))
  (redraw!)
  (refresh!))

(defn list-rows!
  [n]
  (when-not (and (int? n) (<= 3 n 200))
    (throw (ex-info (str "list-rows!: " (pr-str n) " is not a whole number of rows from 3 to 200") {:rows n})))
  (swap! config assoc :list-rows n)
  (when (and (= :split (:view @inbox)) (window-of list-buf))
    (let [in-list (current? list-buf)]
      (close-transcript!)
      (t/ex! "only")
      (layout-split!)
      (redraw!)
      (when-not in-list (other-pane!)))))

(defcommand varv-inbox-toggle-view "Switch between the split/3-column view and the one-buffer outline." []
  (swap! inbox (fn [st] (-> st (update :view {:three-col :outline :split :outline :outline :split}) (assoc :seen-keys #{} :folds nil) with-default-folds)))
  (t/run-command "varv-inbox"))

(defcommand varv-inbox-refresh "Reload the Inbox now, in its current order; pushed changes reload by themselves." []
  (swap! inbox dissoc :held)
  (refresh!))

(defn- shown-order
  [st]
  (vec (for [{:keys [section threads]} (get-in st [:sections :sections]) t threads] [(:id t) section])))

(defn- act-in-place!
  [f & [msg & {:keys [hold]}]]
  (let [st @inbox
        pos (first (keep-indexed #(when (= %2 (:selected st)) %1) (shown-ids st)))]
    (when (and hold (not (:held st)) (:sections st))
      (swap! inbox assoc :held (shown-order st)))
    (act! #(let [r (f)]
             (when pos (swap! inbox assoc :anchor {:pos pos :gen @fetches}))
             r)
          msg)))

(defn- step-list! [n]
  (let [st @inbox
        ids (:list-ids st)
        entries (:queue-entries st)
        [l _] (tern.core/line-col)
        selectable? (fn [x] (or (string? x) (#{:loose :archived} x)))
        nxt (loop [i (+ l n)]
              (cond (or (< i 0) (>= i (count ids))) l
                    (selectable? (get ids i)) i
                    :else (recur (+ i n))))
        id (get ids nxt)
        entry (get entries nxt)]
    (when (not= nxt l)
      (goto-line! list-buf nxt)
      (swap! inbox assoc :last-list-line nxt))
    (when (or (not= nxt l) (not= id (:selected st)))
      (activate-list-entry! id entry))))

(defcommand varv-threads-next "Next thread." [] (step-list! 1))
(defcommand varv-threads-previous "Previous thread." [] (step-list! -1))

(defn- waiting-ids [] (waiting-ids-of @inbox))

(defn- step-waiting! [n]
  (let [ws (waiting-ids)
        all (vec (keep #(when (string? %) %) (:list-ids @inbox)))
        cur (or (:thread (here)) (:selected @inbox))
        i (.indexOf all cur)
        order (if (pos? n) (concat (drop (inc i) all) (take (inc i) all)) (concat (reverse (take i all)) (reverse (drop i all))))
        target (some (set ws) order)]
    (if target
      (do (select! target) (draw-list!)
          (when (= :outline (:view @inbox))
            (let [st @inbox, src (:outline-src st)
                  h (some #(when (= target (:key %)) %) (v/outline (:lines st)))]
              (goto-line! outline-buf (or (some (fn [[vl s]] (when (= s (:line h)) vl)) (map-indexed vector src)) 0)))))
      (t/message "no thread waits on you"))))

(defcommand varv-inbox-next-waiting "Next thread waiting on you." [] (step-waiting! 1))
(defcommand varv-inbox-previous-waiting "Previous thread waiting on you." [] (step-waiting! -1))

(defn- step-map! [n]
  (let [tgts (:map-targets @inbox)
        [l _] (tern.core/line-col)
        nxt (loop [i (+ l n)] (cond (or (< i 0) (>= i (count tgts))) l (some? (get tgts i)) i :else (recur (+ i n))))]
    (when (not= nxt l) (goto-line! map-buf nxt))
    (follow-list!)))

(defcommand varv-map-next "Next item or goal in the map." [] (step-map! 1))
(defcommand varv-map-previous "Previous item or goal in the map." [] (step-map! -1))

(defn col-move!
  "Move focus left (-1) or right (+1) across the 3 Agent Page columns."
  [dir]
  (let [cols (vec (keep #(when-let [w (window-of %)] [% w]) [map-buf list-buf thread-buf]))
        cur (:name (t/buffer))
        idx (first (keep-indexed #(when (= cur (first %2)) %1) cols))]
    (when (and idx (> (count cols) 1))
      (let [nxt (max 0 (min (dec (count cols)) (+ idx dir)))]
        (when (not= nxt idx)
          (tern.core/select-window! (:index (second (nth cols nxt)))))))))

(defcommand varv-col-left "Focus the column to the left (h)." [] (col-move! -1))
(defcommand varv-col-right "Focus the column to the right (l)." [] (col-move! 1))

(defcommand varv-inbox-goal "Toggle the Goal view for the current item (g o)." []
  (let [st @inbox
        {:keys [goal thread entry]} (here)
        g (or goal
              (:goal entry)
              (when (not= :plan (:kind entry))
                (or (get-in st [:threads-by-id (or thread (:selected st)) :row :goal])
                    (get-in st [:details (or thread (:selected st)) :goal]))))]
    (cond
      (= :goal (:detail-mode st))
      (do (swap! inbox assoc :detail-mode (or (:pre-goal-mode st) :thread))
          (draw-thread!))

      g
      (do (swap! inbox assoc :pre-goal-mode (:detail-mode st) :detail-mode :goal :selected-goal g)
          (draw-map!)
          (draw-thread!))

      :else
      (t/message "this item has no goal"))))

(defn other-pane! []
  (if-let [w (if (current? list-buf) (detail-window) (window-of list-buf))]
    (tern.core/select-window! (:index w))
    (t/message "o: only in the split view")))

(defcommand varv-inbox-other-pane "Move between the selected thread and the thread list under it (o, TAB in the list)." []
  (other-pane!))

(defcommand varv-inbox-fold "Fold or unfold the heading here (TAB); on a tool result, show it whole." []
  (let [{:keys [key]} (here)]
    (when key
      (swap! inbox update :folds #(if (contains? % key) (disj % key) (conj (or % #{}) key)))
      (redraw!))))

(defcommand varv-inbox-fold-all "Fold every heading, or unfold them all (S-TAB)." []
  (swap! inbox (fn [{:keys [view lines thread-lines folds] :as st}]
                 (let [src (if (and (= :split view) (nil? lines)) thread-lines lines)
                       all (set (map :key (v/outline (or src []))))]
                   (assoc st :folds (if (seq folds) #{} (set (filter #(str/includes? % "/") all)))))))
  (redraw!))

(defn- open-ask-ids [id]
  (vec (for [{:keys [id state]} (sort-by :seq (:asks (call! {:command :thread :args {:id id}}))) :when (= :open state)] id)))

(defn pick! [n]
  (let [{:keys [thread ask]} (here)]
    (when thread
      (act! #((pane 'pick!) thread n :ask ask) (str "picked " n " on " thread " (s sends)")))))

(doseq [n (range 1 10)]
  (t/command! (str "varv-inbox-pick-" n) (str "Pick option " n " of the ask here.") #(pick! n) :module "tern.mod.varv"))

(defcommand varv-inbox-pick-recommended "Pick the recommended option of the ask here; with none (no open ask, or one without a pick) nothing happens, and no error (T455)." []
  (let [{:keys [thread ask]} (here)]
    (when thread
      (act! #(let [t (call! {:command :thread :args {:id thread}})
                   a (or (some (fn [a] (when (= ask (:id a)) a)) (:asks t)) (last (filter (fn [a] (= :open (:state a))) (sort-by :seq (:asks t)))))
                   n (some (fn [[i o]] (when (= (:id o) (:recommended a)) (inc i))) (map-indexed vector (:options a)))]
               (when n ((pane 'pick!) thread n :ask (:id a)) true))
            #(if % "picked the recommended option (s sends)" (str thread ": nothing recommended to accept"))))))

(defcommand varv-inbox-answer "Answer the ask here in your own words; C-n sends, C-c C-c keeps it as a draft." []
  (let [{:keys [thread ask]} (here)]
    (when thread
      (async! #(let [t (call! {:command :thread :args {:id thread}})
                     a (or ask (first (open-ask-ids thread)))]
                 [a (get-in t [:draft :answers a])])
              (fn [[a text]]
                (if a
                  (compose! {:kind :answer :thread thread :ask a :text text})
                  (compose! {:kind :note :thread thread})))))))

(defcommand varv-inbox-note "Write the thread's note, sent with its picks." []
  (when-let [thread (:thread (here))] (compose! {:kind :note :thread thread})))

(defcommand varv-inbox-send "Send the thread's picks, typed answers and note as one reply." []
  (let [thread (thread-here)]
    (act! #((pane 'send!) thread) #(if % (str "sent " thread) (str thread ": nothing to send")))))

(defcommand varv-inbox-send-all "Send every thread's draft, each as its own reply, after one question." []
  (let [ids (for [{:keys [threads]} (get-in @inbox [:sections :sections]) t threads
                  :when (let [d (:draft t)] (or (seq (:picks d)) (seq (:answers d)) (not (str/blank? (:note d)))))] (:id t))]
    (if (empty? ids)
      (t/message "no drafts to send")
      (when (t/yes? (str "Send drafts of " (str/join " " ids) "?"))
        (act! #(doseq [id ids] ((pane 'send!) id)) (str "sent " (str/join " " ids)))))))

(defcommand varv-inbox-clear "Discard the thread's draft: its picks, answers and note." []
  (let [thread (thread-here)]
    (act! #(call! {:command :discard-draft! :args {:thread thread}}) (str "discarded " thread "'s draft"))))

(defcommand varv-inbox-approve "Approve the review here, at the revision and evidence it shows." []
  (let [{:keys [thread ask]} (here)]
    (act-in-place! #((pane 'approve!) thread ask) (str "approved " thread))))

(defcommand varv-inbox-dismiss "Close the thread's asks: its Worker stops waiting." []
  (let [thread (thread-here)]
    (when (t/yes? (str "Dismiss " thread "'s asks?"))
      (act-in-place! #(call! {:command :dismiss! :args {:thread thread}}) (str "dismissed " thread)))))

(defcommand varv-inbox-read "Mark the thread read without opening its Worker." []
  (let [thread (thread-here)] (act-in-place! #((pane 'read!) [thread] true) nil :hold true)))

(defcommand varv-inbox-unread "Mark the thread unread." []
  (let [thread (thread-here)] (act-in-place! #((pane 'read!) [thread] false) nil :hold true)))

(defcommand varv-inbox-read-all "Mark every unread thread read." []
  (act-in-place! #((pane 'read!) ["all"] true) "all read" :hold true))

(defn- accept-followup! [id]
  (let [entry (:selected-entry @inbox)
        needs-project? (and (= id (:id entry)) (nil? (:thread entry)) (nil? (:project entry)))
        project (when needs-project?
                  (let [ps (sort (map name (keys (call! {:command :projects}))))]
                    (when (seq ps) (t/select (str "Project for " id ": ") ps))))]
    (when (and (or (not needs-project?) project)
               (t/yes? (str "Accept " id ": start a Worker" (when project (str " in " project)) "?")))
      (act! #(call! {:command :accept-followups!
                     :args (cond-> {:ids [id]} project (assoc :project project))})
            #(str "accepted " id " into " (:thread %) " (" (:id %) ")")))))

(defn- dismiss-followup! [id]
  (act-in-place! #((pane 'dismiss!) [id] nil) (str "dismissed " id)))

(defn- thread-open-followups [thread]
  (mapv :id (call! {:command :followups :args {:thread thread :state :open}})))

(defcommand varv-inbox-accept-all-followups "Accept all open follow-ups on this thread as one Worker." []
  (let [thread (thread-here)
        ids (thread-open-followups thread)]
    (if (empty? ids)
      (t/message (str thread " has no open follow-ups"))
      (when (t/yes? (str "Accept " (count ids) " follow-ups on " thread " as one Worker?"))
        (act! #((pane 'accept!) ids) #(str "accepted " (count ids) " into " (:thread %) " (" (:id %) ")"))))))

(defcommand varv-inbox-dismiss-all-followups "Dismiss all open follow-ups on this thread." []
  (let [thread (thread-here)
        ids (thread-open-followups thread)]
    (if (empty? ids)
      (t/message (str thread " has no open follow-ups"))
      (when (t/yes? (str "Dismiss " (count ids) " follow-ups on " thread "?"))
        (act-in-place! #((pane 'dismiss!) ids nil) (str "dismissed " (count ids) " follow-ups"))))))

(defcommand varv-inbox-defer "Defer the follow-up or plan here until a date, tomorrow, next week or a thread finishing." []
  (let [{:keys [followup plan]} (here)]
    (cond
      plan
      (when-let [w (t/select (str "Defer plan " plan " until: ") ["tomorrow" "next week" "a date…"])]
        (when-let [w (if (= "a date…" w) (some-> (t/read-line* "Until (2026-12-20): ") str/trim not-empty) w)]
          (let [today (java.time.LocalDate/now)
                until (case w
                        "tomorrow" (str (.plusDays today 1))
                        "next week" (str (.plusDays today 7))
                        w)]
            (act-in-place! #(call! {:command :defer-plan! :args {:id plan :until until}})
                           (str "deferred plan " plan " until " until)))))

      followup
      (when-let [w (t/select (str "Defer " followup " until: ") ["tomorrow" "next week" "a date or thread…"])]
        (when-let [w (if (= "a date or thread…" w) (some-> (t/read-line* "Until (2026-12-20) or after (T12): ") str/trim not-empty) w)]
          (act-in-place! #((pane 'defer!) [followup] w) (str "deferred " followup " until " w))))

      :else
      (t/message "d defers a follow-up or plan"))))

(defcommand varv-inbox-edit "Edit the selected Desk goal plan (title or any item) before accepting (e)." []
  (if-let [pid (:plan (here))]
    (let [cur (some #(when (= pid (:id %)) %) (get-in @inbox [:sections :queue :plans]))
          choices (into ["Goal title"] (map #(str (:ref %) " " (:title %)) (:items cur)))]
      (when-let [picked (t/select (str "Edit " pid ": ") choices)]
        (if (= "Goal title" picked)
          (when-let [title (some-> (t/read-line* (str "Goal title [" (:title cur) "]: ")) str/trim not-empty)]
            (act! #(call! {:command :edit-plan! :args {:id pid :title title}}) (str "updated plan " pid)))
          (let [ref (first (str/split picked #" " 2))
                it (some #(when (= ref (:ref %)) %) (:items cur))]
            (when-let [new-title (some-> (t/read-line* (str ref " title [" (:title it) "]: ")) str/trim not-empty)]
              (let [updated (mapv #(if (= ref (:ref %)) (assoc % :title new-title) %) (:items cur))]
                (act! #(call! {:command :edit-plan! :args {:id pid :items updated}})
                      (str "updated " ref " in plan " pid))))))))
    (t/message "e edits a proposed goal plan")))

(defcommand varv-inbox-archive "Accept the plan or follow-up here, else archive the thread (asking first if a Worker or ask would be lost)." []
  (let [{:keys [followup plan]} (here)]
    (cond
      plan
      (when (t/yes? (str "Accept plan " plan " and start its ready items?"))
        (act! #(call! {:command :accept-plan! :args {:id plan}})
              #(str "accepted " plan " -> " (:goal %) " (" (count (:started %)) " started)")))

      followup
      (accept-followup! followup)

      :else
      (let [thread (thread-here)
            row (get-in @inbox [:threads-by-id thread :row])
            live-w (:worker row)
            open-asks (count (:asks row))
            risky? (or live-w (pos? open-asks))]
        (when (or (not risky?)
                  (t/yes? (str "Archive " thread "? "
                               (str/join " and "
                                         (remove nil? [(when live-w (str "live Worker " live-w " will stop counting"))
                                                       (when (pos? open-asks) (str open-asks " open ask(s) will be dismissed"))]))
                               ".")))
          (act-in-place! #(call! {:command :archive! :args {:thread thread}}) (str "archived " thread)))))))

(defcommand varv-inbox-cancel "Dismiss the plan or follow-up here, else cancel the thread's Worker, after asking." []
  (let [{:keys [followup plan]} (here)]
    (cond
      plan
      (when (t/yes? (str "Dismiss plan " plan "?"))
        (act-in-place! #(call! {:command :dismiss-plan! :args {:id plan :reason "Dismissed from inbox"}}) (str "dismissed plan " plan)))

      followup
      (dismiss-followup! followup)

      :else
      (let [thread (thread-here)]
        (when (t/yes? (str "Cancel " thread "'s Worker?"))
          (act! #((pane 'cancel!) thread) (str "cancelled " thread)))))))

(defcommand varv-inbox-resume "Resume a Worker whose session ended, or one a usage limit paused." []
  (let [thread (thread-here)] (act! #(call! {:command :resume! :args {:thread thread}}) (str "resuming " thread))))

(defcommand varv-inbox-do-not-disturb "Turn varv's desktop notifications off, or back on." []
  (async! #(let [f ((requiring-resolve 'varv.super.client/policy-file))]
             ((requiring-resolve 'varv.super.notify/toggle-dnd!) (when (.exists (.toFile f)) (edn/read-string (slurp (str f))))))
          #(t/message (if % "Do not disturb: varv notifications are off; gn turns them on" "varv notifications are on"))))

(defn- rex-jjui [arg]
  (async! #(let [{:keys [exit err]} (t/sh (System/getenv "HOME") "rex-jjui" arg)] (when-not (zero? exit) (throw (ex-info (str "rex-jjui: " err) {}))))))

(defcommand varv-inbox-jjui "jjui on the thread's workspace, or its repo once that is gone, in a Rex layer." []
  (let [thread (thread-here)]
    (async! #((pane 'workdir) (call! {:command :thread :args {:id thread}})) rex-jjui)))

(defcommand varv-inbox-jjui-close "Close the jjui layer varv-inbox-jjui opened." [] (rex-jjui "--close"))

(defn conversations-dir []
  (str (app-dir (or (System/getenv "XDG_DATA_HOME") (str (System/getenv "HOME") "/.local/share"))) "/conversations"))

(defn chain-end
  [id]
  (loop [id id n 0]
    (let [f (java.io.File. (str (conversations-dir) "/" id "/continued-in"))]
      (if (and (.exists f) (< n 100)) (recur (str/trim (slurp f)) (inc n)) id))))

(def first-messages
  300)

(def first-bytes
  (* 4 1024 1024))

(defn read-tail
  [file]
  (let [f (java.io.File. file)
        n (.length f)
        from (max 0 (- n first-bytes))]
    (if (zero? n)
      ["" 0]
      (with-open [r (java.io.RandomAccessFile. f "r")]
        (let [b (byte-array (- n from))]
          (.seek r from)
          (.readFully r b)
          (let [s (String. b "UTF-8")]
            [(if (pos? from) (subs s (inc (or (str/index-of s "\n") -1))) s) n]))))))

(defn read-new
  [file offset]
  (let [f (java.io.File. file)
        n (.length f)]
    (if (<= n offset)
      ["" offset]
      (with-open [r (java.io.RandomAccessFile. f "r")]
        (let [len (int (min (- n offset) (* 16 1024 1024)))
              b (byte-array len)]
          (.seek r offset)
          (.readFully r b)
          [(String. b "UTF-8") (+ offset len)])))))

(defn- parse-json [l] (try ((requiring-resolve 'cheshire.core/parse-string) l true) (catch Throwable _ nil)))

(defonce images-sent (atom #{}))

(defn image-config [] {:width 48 :ratio 0.45})

(defn png-size [path]
  (try (with-open [in (java.io.FileInputStream. (str path))]
         (let [b (byte-array 24)]
           (when (= 24 (.read in b))
             (let [u32 (fn [at] (reduce (fn [n i] (+ (* n 256) (bit-and 0xff (aget b (+ at i))))) 0 (range 4)))]
               [(u32 16) (u32 20)]))))
       (catch Throwable _ nil)))

(defn expand-home [p] (if (str/starts-with? p "~/") (str (System/getenv "HOME") (subs p 1)) p))

(defn with-images
  [lines start]
  (let [{:keys [width ratio]} (image-config)]
    (loop [ls lines out [] marks [] cmds []]
      (if-let [[l & more] (seq ls)]
        (let [pngs (filter #(.exists (java.io.File. (expand-home %))) (v/png-paths l))]
          (if (empty? pngs)
            (recur more (conj out l) marks cmds)
            (let [[out marks cmds]
                  (reduce (fn [[out marks cmds] p]
                            (let [path (expand-home p)
                                  id (v/image-id (str path " " (.lastModified (java.io.File. path))))
                                  [cols rows] (v/image-size (or (png-size path) [1 1]) width ratio)
                                  at (+ start (count out))]
                              [(into out (v/image-lines cols rows))
                               (into marks (for [r (range rows)] [(+ at r) id r]))
                               (conj cmds [id (v/image-command path id cols rows)])]))
                          [(conj out l) marks cmds] pngs)]
              (recur more out marks cmds))))
        {:lines out :images marks :commands cmds}))))

(defn send-images! [cmds]
  (doseq [[id c] cmds :when (not (@images-sent id))]
    (swap! images-sent conj id)
    (tern.core/term-write! c)))

(defn- render-messages
  [name msgs open start]
  (let [cols (text-cols-of (or (:w (window-of name)) (:w (some #(when (= (:index %) (tern.core/window)) %) (tern.core/windows))) 100))]
    (with-images (vec (mapcat #(v/message-lines % open cols) msgs)) start)))

(defn draw-transcript!
  [name]
  (let [{:keys [msgs open title workers worker]} (get @transcripts name)
        head (cond-> [(str title)]
               (seq workers) (conj (v/workers-line workers worker)))
        {:keys [lines images commands]} (render-messages name msgs open (count head))
        h (show! name (str/join "\n" (concat head lines)) "org" :glass true)]
    (swap! transcripts update name assoc :line-count (+ (count head) (count lines)) :images images)
    (tern.core/set-images! h (vec images))
    (send-images! commands)
    (t/run-hook :varv-transcript name)
    h))

(defn tail!
  [name]
  (when-let [{:keys [conv file offset rest] :as tr} (get @transcripts name)]
    (if-not (handle-of name)
      (swap! transcripts dissoc name)
      (let [newest (chain-end conv)]
        (if (not= newest (:current tr))
          (do (swap! transcripts update name assoc :current newest :file (str (conversations-dir) "/" newest "/messages.jsonl") :offset 0 :rest "" :line-count (inc (:line-count tr)))
              (tern.core/append! (handle-of name) (str "\n* [varv] continued in " newest)))
          (let [[s off] (read-new file offset)]
            (when (seq s)
              (let [[ls rest'] (v/split-complete (str rest s))
                    msgs (keep parse-json ls)
                    {:keys [lines images commands]} (render-messages name msgs (:open tr) (:line-count tr))
                    h (handle-of name)]
                (swap! transcripts update name (fn [t] (-> t (assoc :offset off :rest rest')
                                                         (update :msgs into msgs)
                                                         (update :line-count + (count lines))
                                                         (update :images into images))))
                (when (seq lines)
                  (tern.core/append! h (str "\n" (str/join "\n" lines)))
                  (when (seq images) (tern.core/set-images! h (vec (get-in @transcripts [name :images]))))
                  (send-images! commands)
                  (t/run-hook :varv-transcript name))))))))))

(defn tail-all! [] (doseq [n (keys @transcripts)] (tail! n)))

(defn read-transcript!
  [name {:keys [conv] :as entry}]
  (let [current (chain-end conv)
        file (str (conversations-dir) "/" current "/messages.jsonl")
        [s off] (read-tail file)
        [ls rest] (v/split-complete s)]
    (swap! transcripts assoc name (assoc entry :current current :file file :offset off :rest rest :open #{}
                                         :msgs (vec (take-last first-messages (keep parse-json ls)))))
    (draw-transcript! name)
    (let [end! #(tern.core/set-cursor! (tern.core/buf-len))]
      (if (current? name) (end!) (some-> (window-of name) (in-window end!))))))

(def router-buf "*varv Router*")

(defcommand varv-router "The Router's conversation; what you write goes to the Router." []
  (close-transcript!)
  (read-transcript! router-buf {:conv "router" :target :router :title "Router"})
  (transcript-keys! router-buf)
  (composer! {:kind :say :to :router})
  (two-panes! router-buf compose-buf)
  (tern.core/select-window! (:index (window-of router-buf)))
  (tern.core/set-cursor! (tern.core/buf-len))
  (t/every! ::tail 500 tail-all!))

(defn- leave-router! []
  (let [h (handle-of router-buf)
        utkik-back? (and (contains? @t/commands "utkik-return")
                         (not (handle-of thread-buf)) (not (handle-of list-buf)) (not (handle-of outline-buf))
                         (or (handle-of "*utkik thread*") (handle-of "*utkik threads*")))
        view (when (and (handle-of thread-buf) (handle-of list-buf)) (:view @inbox))]
    (forget-transcript! router-buf)
    (cond utkik-back? (do (close-composer!) (t/run-command "utkik-return"))
          (= :three-col view) (layout-three-col!)
          (= :split view) (two-panes! thread-buf list-buf)
          (handle-of outline-buf) (do (t/ex! "only") (display! outline-buf)))
    (when (or (#{:three-col :split} view) (handle-of outline-buf)) (redraw!))
    (tern.core/kill-buffer! h)))

(defcommand varv-transcript-quit "Back from this page (q): to where RET opened the Worker, or from the Router to the Inbox." []
  (if (current? transcript-buf)
    (let [{:keys [from thread]} (:transcript @inbox)]
      (close-transcript!)
      (some-> (window-of from) :index tern.core/select-window!)
      (redraw!)
      (when (and (current? outline-buf) (not= thread (:thread (here))))
        (goto! thread nil)))
    (leave-router!)))

(defonce ^:private worker-fetches (atom 0))

(defn fetch-worker!
  [thread {:keys [from step id]} wanted? done]
  (let [n (swap! worker-fetches inc)]
    (async! #(call! {:command :thread :args {:id thread}})
            (fn [{:keys [workers] :as t}]
              ;; The fetch is slow enough to move on during it; a late answer must not take over the pane.
              (when (and (= n @worker-fetches) (wanted?))
                (let [w (cond id (some #(when (and (= id (:id %)) (:conversation %)) %) workers)
                              from (v/worker-beside workers from step)
                              :else (v/latest-worker t))]
                  (cond w (done {:conv (:conversation w) :target thread :worker (:id w) :workers workers :title (str thread " " (:id w))})
                        from (t/message (str from " is " thread "'s " (if (neg? step) "first" "latest") " Worker with a transcript"))
                        :else (t/message thread "has no Worker with a transcript yet"))))))))

(defn- refetch-worker!
  [name opts]
  (let [{:keys [target]} (get @transcripts name)]
    (fetch-worker! target opts #(and (window-of name) (= target (:target (get @transcripts name)))) #(read-transcript! name %))))

(defn step-worker! [step]
  (let [name (:name (t/buffer))
        {:keys [worker]} (get @transcripts name)]
    (if worker
      (refetch-worker! name {:from worker :step step})
      (t/message "[w and ]w step through a thread's Workers, in a Worker's transcript"))))

(defn reload-transcript! []
  (let [name (:name (t/buffer))
        {:keys [worker conv] :as tr} (get @transcripts name)]
    (cond worker (refetch-worker! name {:id worker})
          conv (read-transcript! name tr))))

(defn open-worker!
  [thread]
  (if-let [w (when (= thread (:thread (:transcript @inbox))) (window-of transcript-buf))]
    (tern.core/select-window! (:index w))
    (let [from (:name (t/buffer))]
      (fetch-worker! thread nil
                     #(when-let [w (and (not (window-of compose-buf)) (window-of from))]
                        ;; In the outline the cursor reaches a thread opened by name only once a refresh lands its jump.
                        (or (= thread (:thread (:jump @inbox)))
                            (= thread (if (= from outline-buf) (in-window w (fn [] (:thread (here)))) (:selected @inbox)))))
                     (fn [worker]
                       (close-transcript!)
                       (when (and (= from list-buf) (not (window-of thread-buf))) (layout-split!))
                       (tern.core/select-window! (:index (window-of (if (= from list-buf) thread-buf from))))
                       (swap! inbox #(-> % (dissoc :jump) (assoc :transcript {:thread thread :from from :back (:name (t/buffer))})))
                       (read-transcript! transcript-buf worker)
                       (t/every! ::tail 500 tail-all!)
                       (async! #((pane 'read!) [thread] true)))))))

(defcommand varv-transcript-previous-worker "The transcript of the thread's Worker before this one." []
  (step-worker! -1))

(defcommand varv-transcript-next-worker "The transcript of the thread's Worker after this one." []
  (step-worker! 1))

(defcommand varv-inbox-open "Show the thread's Worker transcript over the thread list, and mark the thread read." []
  (open-worker! (thread-here)))

(defn- open-thing! [{:keys [url path]}]
  (cond url (async! #(t/sh (System/getenv "HOME") "xdg-open" url))
        (and path (re-find #"\.html?$" path)) (async! #(let [view (str (System/getenv "HOME") "/.local/bin/view")]
                                                        (if (.exists (java.io.File. view)) (t/sh (System/getenv "HOME") view (expand-home path))
                                                            (t/sh (System/getenv "HOME") "xdg-open" (expand-home path)))))
        path (tern.core/open! (expand-home path))))

(defn thing-here []
  (let [[l c] (tern.core/line-col)] (v/thing-at (line-text l) c)))

(defcommand varv-open-at-point "Open the path or URL under the cursor: a file in Tern, a doc in Chrome, a URL in the browser." []
  (if-let [x (thing-here)] (open-thing! x) (t/message "no path or URL here")))

(defcommand varv-inbox-ret "Pick the option here, toggle archived/loose, open a link, or open the thread's Worker." []
  (let [{:keys [line thread key row map-target]} (here)]
    (cond (= :archived row) (do (swap! inbox update :show-archived not) (draw-list!))
          (or (= :loose row) (= :loose (:kind map-target)))
          (do (swap! inbox update :show-loose not)
              (draw-list!)
              (when (current? map-buf) (col-move! 1)))
          (current? list-buf) (when thread (open-worker! thread))
          (and line (v/option-at line)) (pick! (v/option-at line))
          (thing-here) (open-thing! (thing-here))
          (and key (str/ends-with? key "/Worker")) (open-worker! thread)
          thread (open-worker! thread))))

(defn fold-result!
  []
  (let [name (:name (t/buffer))
        [l _] (tern.core/line-col)
        lines (str/split-lines (tern.core/text 0 (tern.core/buf-len)))]
    (when-let [id (v/result-id (get-in @transcripts [name :msgs]) (v/result-at lines l))]
      (swap! transcripts update-in [name :open] #(if (contains? % id) (disj % id) (conj % id)))
      (draw-transcript! name)
      (goto-line! name l)
      true)))

(defcommand varv-transcript-fold "On a tool result, show it whole, or cut it again; elsewhere, move to the thread list (TAB)." []
  (or (fold-result!) (when (current? transcript-buf) (other-pane!))))

(defcommand varv-transcript-reload "Fetch the thread's Workers again and draw the transcript from its file." []
  (reload-transcript!))

(def compose-buf "*varv write*")
(def compose-rows 6)
(defonce composing (atom nil))

(defn- same-target? [a b]
  (= (select-keys a [:kind :to :thread :ask]) (select-keys b [:kind :to :thread :ask])))

(defn composer!
  [{:keys [text] :as target}]
  (let [keep? (and (nil? text) (handle-of compose-buf) (same-target? target @composing))]
    (reset! composing target)
    (if keep?
      (tern.core/show-buffer! (handle-of compose-buf))
      (tern.core/scratch! compose-buf (or text "")))
    (tern.core/readonly! false)
    (tern.core/set-lang! "markdown")
    (glass! :cursor true)))

(defonce ^:private unsent (atom {}))

(defn take-unsent!
  [thread]
  (get (first (swap-vals! unsent dissoc thread)) thread))

(defn steer-worker!
  [thread text]
  (try (call! {:command :steer! :args {:thread thread :text text}})
       (catch Throwable e
         (swap! unsent update thread #(str/join "\n\n" (remove nil? [% text])))
         (throw (ex-info (str "not sent to " thread "'s Worker: " (or (ex-message e) e) "; i brings the text back") (or (ex-data e) {}) e)))))

(defn steered-message
  [thread {:keys [worker started reason]}]
  (cond (and started worker) (str "sent to " worker ", started on " thread)
        started (str "kept for " thread "'s next Worker" (when reason (str ": " (if (keyword? reason) (name reason) reason))))
        :else (str "sent to " worker " about " thread)))

(defn worker-hint [thread]
  (str "To " thread "'s Worker: C-n sends, C-c C-k discards"))

(defn compose!
  [{:keys [kind thread ask text] :as target} & [{:keys [focus] :or {focus true}}]]
  (when-let [w (and (current? list-buf) (not (window-of compose-buf)) (detail-window))]
    (tern.core/select-window! (:index w)))
  (let [back (tern.core/window)]
    (if-let [w (window-of compose-buf)]
      (tern.core/select-window! (:index w))
      (tern.core/split-below! compose-rows))
    (composer! target)
    (if focus
      (do (tern.core/set-cursor! (tern.core/buf-len))
          (when-not (= :insert (tern.core/mode)) (t/keys! "A")))
      (tern.core/select-window! back)))
  (t/message (case kind
               :say "To the Router: C-n sends, C-c C-k discards"
               :worker (worker-hint thread)
               :answer (str "Answer " thread " " ask ": C-n sends, C-c C-c keeps it as a draft, C-c C-k discards")
               :note (str thread "'s note: C-n sends with the picks, C-c C-c keeps it, C-c C-k discards"))))

(defn- composed-text []
  (if-let [h (handle-of compose-buf)]
    (if (current? compose-buf)
      (str/trim (tern.core/text 0 (tern.core/buf-len)))
      (in-window (window-of compose-buf) #(str/trim (tern.core/text 0 (tern.core/buf-len)))))
    ""))

(defn- close-composer! []
  (reset! composing nil)
  (when (= :insert (tern.core/mode)) (t/keys! "<Esc>"))
  (when-let [h (handle-of compose-buf)]
    (when-let [w (window-of compose-buf)]
      (tern.core/select-window! (:index w))
      (t/ex! "close"))
    (tern.core/kill-buffer! h)))

(defn- chat?
  []
  (window-of router-buf))

(defn- close-worker-composer! []
  (close-composer!)
  (some-> (detail-window) :index tern.core/select-window!))

(defn- utkik-ingest!
  [text origin images & [opts]]
  (let [source (if (#{:popup :tern :cli :phone :voice :local} origin) origin :tern)
        req-id (utkik-client/new-id)
        {:keys [provider model orchestrate fast chat mission]} opts
        args (cond-> {:source source :actor :owner :kind :explicit :text text :async true}
               (seq images) (assoc :attachments (vec images))
               provider (assoc :provider (name provider))
               model (assoc :model (str model))
               orchestrate (assoc :orchestrate true)
               fast (assoc :fast true)
               (some? chat) (assoc :chat (boolean chat))
               mission (assoc :mission (str mission)))
        r (loop [attempt 0]
            (let [res (try (let [resp (utkik-client/call! (utkik-client/data-dir) :ingest! args {:id req-id})]
                             (if (contains? resp :ok)
                               {:ok (:ok resp)}
                               {:err (ex-info (str (some-> (:error resp) name)
                                                   (when (:message resp) (str ": " (:message resp))))
                                              (dissoc resp :message))}))
                           (catch Throwable e {:err e}))]
              (if (contains? res :ok)
                (:ok res)
                (let [e (:err res)
                      transient? (or (= :timeout (:error (ex-data e)))
                                     (instance? java.io.IOException e))]
                  (if (and transient? (< attempt 3))
                    (do (Thread/sleep (long (* 400 (inc attempt))))
                        (recur (inc attempt)))
                    (throw e))))))]
    (cond-> {:to :utkik :verdict (:verdict r)}
      (:ticket r) (assoc :ticket (:ticket r)))))

(defn- varv-thread-handle?
  [text]
  (boolean (re-find #"^(?:T|t)\d+(?:[\s,:;.-]|$)" (str/trim (str text)))))

(defn capture!
  "Hand TEXT directly to the controller via :capture! when utkik/Desk is not
  running: steers THREAD if named, else files a Loose proposed item in Ready
  to start so capture works even with the Desk off."
  [text thread _opts]
  (let [r (call! {:command :capture!
                  :args {:text (if thread (str thread " " text) text)
                         :origin :popup}})]
    (cond-> {:to :varv}
      (:thread r) (assoc :thread (:thread r))
      (:followup r) (assoc :followup (:followup r)))))

(def ^:dynamic *capture*
  "What takes a request when utkik cannot: `capture!`, unless bound."
  nil)

(defn thread-and-body
  "A message that opens with a thread's handle, as [THREAD BODY]:
  \"t12: keep going\" is [\"T12\" \"keep going\"]. Nil when it names none."
  [text]
  (when-let [[_ handle body] (re-find #"(?s)^\s*([Tt]\d+)[\s,:;.-]*(.*)$" (str text))]
    [(str/upper-case handle) (str/trim body)]))

(defn- request!
  "Hand TEXT to utkik, or, when no utkik daemon runs, to the controller
  itself (`capture!`). Attachments need utkik: without it the request is
  refused, not sent without them."
  [text thread origin images opts]
  (try (utkik-ingest! (if thread (str thread " " text) text) origin images opts)
       (catch clojure.lang.ExceptionInfo e
         (cond (not= :down (:error (ex-data e))) (throw e)
               (seq images) (throw (ex-info "utkik is not running, and only it takes attachments" {:error :down} e))
               :else ((or *capture* capture!) text thread opts)))))

(defn say!
  [text to & [origin images opts]]
  (let [target-thread? (or (string? to) (varv-thread-handle? text))]
    (if-not target-thread?
      (request! text nil (or origin :tern) images opts)
      (let [text (if (string? to) (str to " " text) text)
            go (fn [origin] (call! {:command :say! :args (cond-> {:text text :origin origin} (seq images) (assoc :images (vec images)))}))
            old? (fn [e] (and (= :invalid (:error (ex-data e))) (= :origin (:field (ex-data e)))))]
        (try
          (loop [[o & more] (distinct [(or origin :tern) :tern :rex])]
            (let [r (try (go o) (catch clojure.lang.ExceptionInfo e (if (and (seq more) (old? e)) ::old (throw e))))]
              (cond (not= ::old r) (cond-> r (not= o (or origin :tern)) (assoc :old-controller o))
                    :else (recur more))))
          (catch clojure.lang.ExceptionInfo e
            (if (= :router-disabled (:error (ex-data e)))
              (let [[thread body] (thread-and-body text)]
                (request! body thread (or origin :tern) images opts))
              (throw e))))))))

(defn- sent-message [{:keys [to thread ticket old-controller warning]}]
  (str "sent to " (cond (= :utkik to) (str "utkik" (when ticket (str " (" ticket ")")))
                        (= :router to) "the Router"
                        (= :varv to) "varv"
                        to (str to)
                        :else "utkik")
       (when thread (str " about " thread))
       (when warning (str " (" warning ")"))
       (when old-controller (str " (as " (name old-controller) ": varv runs code from before this origin)"))))

(defcommand varv-compose-send "Send what the composer holds (C-n)." []
  (let [{:keys [kind thread ask to]} @composing
        text (composed-text)]
    (cond
      (nil? kind) (t/message "nothing to send")
      (and (#{:say :worker} kind) (str/blank? text)) (t/message "write something first")
      (= :worker kind)
      (do (close-worker-composer!)
          (async! #(steer-worker! thread text) #(t/message (steered-message thread %))))
      :else
      (do (if (and (= :say kind) (chat?))
            (tern.core/scratch! compose-buf "")
            (close-composer!))
          (case kind
            :say (async! #(say! text to) #(t/message (sent-message %))
                         (fn [_] (when-let [h (handle-of compose-buf)]
                                   (when (str/blank? (composed-text)) (tern.core/set-text! h text)))))
            :answer (act! #(do ((pane 'answer!) thread ask text) ((pane 'send!) thread)) (str "sent " thread))
            :note (act! #(do ((pane 'note!) thread text) ((pane 'send!) thread)) (str "sent " thread)))))))

(defcommand varv-compose-keep "Keep the answer or note as the thread's draft without sending (C-c C-c)." []
  (let [{:keys [kind thread ask]} @composing
        text (composed-text)]
    (if (= :worker kind) (close-worker-composer!) (close-composer!))
    (case kind
      :worker (t/message "discarded: a message to a Worker has no draft")
      :answer (act! #((pane 'answer!) thread ask text) (str "kept as " thread "'s draft"))
      :note (act! #((pane 'note!) thread text) (str "kept as " thread "'s note"))
      (t/message "discarded: only answers and notes keep a draft"))))

(defcommand varv-compose-discard "Close the composer without sending (C-c C-k); under the Router, empty it." []
  (cond (= :worker (:kind @composing)) (close-worker-composer!)
        (chat?) (tern.core/scratch! compose-buf "")
        :else (close-composer!))
  (t/message "discarded"))

(defcommand varv-write "Write to this view's Router or Worker; C-n sends." []
  (let [{:keys [target]} (get @transcripts (:name (t/buffer)))
        typing? (and (window-of compose-buf) (= target (:thread @composing)))]
    (compose! (if (string? target)
                {:kind :worker :thread target :text (when-not typing? (take-unsent! target))}
                {:kind :say :to :router}))))

(defcommand varv-write-paste "Cmd+V in a Router or Worker transcript: the text goes into its composer, as i then Cmd+V would put it." []
  (t/run-command "varv-write")
  (when (and (current? compose-buf) (= :insert (tern.core/mode)))
    (tern.core/feed (tern.core/parse-key "<paste>"))))

(defcommand varv-say "Say something to varv's Router (name a thread as T12 to aim it)." []
  (compose! {:kind :say :to :router}))

(def popup-buf "*varv popup*")

(defn popup-draft-file []
  (str (app-dir (or (not-empty (System/getenv "XDG_STATE_HOME")) (str (System/getenv "HOME") "/.local/state"))) "/popup-draft.md"))

(defn- inbox-selection-target
  "Determine the popup's initial target: ONLY addresses the Inbox's selected
  ask/worker/goal when explicitly opened from a focused varv Inbox window
  (TERN_VARV_POPUP_FROM_INBOX=1); otherwise ALWAYS defaults to Desk so a capture
  from another window can never accidentally answer an old ask."
  []
  (if (not= "1" (System/getenv "TERN_VARV_POPUP_FROM_INBOX"))
    {:kind :desk}
    (try
      (let [state-f (java.io.File. (str (app-dir (or (not-empty (System/getenv "XDG_STATE_HOME")) (str (System/getenv "HOME") "/.local/state"))) "/inbox.edn"))]
        (if-not (.exists state-f)
          {:kind :desk}
          (let [{:keys [selected]} (edn/read-string (slurp state-f))
                {:keys [thread ask goal worker kind]} selected]
            (cond (and thread ask) {:kind :ask :thread thread :ask ask :goal goal}
                  (and thread worker) {:kind :worker :thread thread :worker worker :goal goal}
                  (and (= :goal kind) goal) {:kind :goal :goal goal}
                  :else {:kind :desk}))))
      (catch Throwable _ {:kind :desk}))))

(defonce popup (atom nil))

(def popup-shot-buf "*varv popup shot*")

(defn popup-image
  []
  (some-> (System/getenv "TERN_VARV_POPUP_IMAGE") not-empty (#(when (.exists (java.io.File. %)) %))))
(def popup-box-rows 6)

(defn- drop-shot!
  []
  (let [{:keys [image sent]} @popup]
    (when (and image (not sent))
      (.delete (java.io.File. image))
      (swap! popup dissoc :image))))

(defn- fit
  [s n]
  (if (<= (count s) n) s (str (subs s 0 (max 0 (dec n))) "…")))

(defn- draw-shot!
  [image [rows cols] send?]
  (let [[pw ph] (or (png-size image) [16 10])
        {:keys [ratio]} (image-config)
        room (max 2 (- rows popup-box-rows 1 1))
        width (max 4 (min (- cols 2) (long (/ room (* ratio (/ (double ph) (max 1 pw))))) 128))
        [icols irows] (v/image-size [pw ph] width ratio)
        id (v/image-id (str image " " (.lastModified (java.io.File. image)) " " icols "x" irows))
        heading (fit (format "Screenshot %dx%d, sent with your words" pw ph) (max 1 (dec cols)))
        h (show! popup-shot-buf (str/join "\n" (cons heading (v/image-lines icols irows))) "markdown" :glass true)]
    (tern.core/set-images! h (vec (for [r (range irows)] [(inc r) id r])))
    (when send? (send-images! [[id (v/image-command image id icols irows)]]))))

(defn- show-shot!
  [image]
  (draw-shot! image (tern.core/size) false)
  (let [drawn (atom nil)]
    (t/every! ::popup-shot 200 (fn []
                                 (let [size (tern.core/size)]
                                   (when (not= size @drawn)
                                     (reset! drawn size)
                                     (draw-shot! image size true)))))))

(defn- popup-text []
  (if (handle-of popup-buf)
    (if (current? popup-buf)
      (tern.core/text 0 (tern.core/buf-len))
      (in-window (window-of popup-buf) #(tern.core/text 0 (tern.core/buf-len))))
    ""))

(defn- persist-draft!
  [text]
  (when (not= text (:saved @popup))
    (tern.core/write-file-async! (popup-draft-file) (when-not (str/blank? text) text))
    (swap! popup assoc :saved text)))

(defn- save-draft!
  []
  (when (and (handle-of popup-buf) (not (:done @popup)))
    (persist-draft! (popup-text))))

(defn- notify!
  [summary body]
  (try
    ((requiring-resolve 'babashka.process/process) {:out :discard :err :discard :in ""}
     "notify-send" "-a" "varv" "-t" "2500" summary body)
    (catch Throwable _ nil)))

(defn- popup-quit!
  [keep]
  (persist-draft! (if keep (popup-text) ""))
  (tern.core/flush-writes! 1000)
  (swap! popup assoc :done true)
  (drop-shot!)
  (t/ex! "qa!"))

(def ^:private popup-providers
  [nil :varv :agy :claude :pi])

(def ^:private popup-models
  {nil     [nil "opus" "sonnet" "agy/gemini-4-neon-high" "agy/gemini-4-neon-medium" "agy/gemini-helium-high"]
   :varv   [nil "claude/claude-opus-5-6" "claude/claude-sonnet-5-5"
            "agy/gemini-4-neon-high" "agy/gemini-4-neon-medium" "agy/gemini-4-neon-low"
            "agy/gemini-helium-high" "agy/gemini-4-carbon-high"]
   :agy    [nil "gemini-4-neon-high" "gemini-4-neon-medium" "gemini-4-neon-low"
            "gemini-helium-high" "gemini-4-carbon-high"]
   :claude [nil "opus" "sonnet" "haiku"]
   :pi     [nil]})

(def ^:private popup-kinds
  [nil :fast :chat :mission])

(defn- cycle-in [xs cur]
  (let [v (vec xs)
        i (.indexOf ^java.util.List v cur)]
    (if (neg? i) (first v) (get v (mod (inc i) (count v))))))

(defn popup-opts
  "Builds the structured utkik override map from the current popup controls, or nil when all default."
  [{:keys [provider model design? kind mission]}]
  (let [m (cond-> {}
            provider (assoc :provider provider)
            model (assoc :model model)
            design? (assoc :orchestrate true)
            (= :fast kind) (assoc :fast true)
            (= :chat kind) (assoc :chat true)
            (= :mission kind) (assoc :chat false)
            mission (assoc :mission mission))]
    (when (seq m) m)))

(defn popup-target-label [{:keys [target mission]}]
  (case (:kind target)
    :ask (str "to " (:thread target) " ask " (:ask target))
    :worker (str "to " (:thread target) " · " (:worker target))
    :goal (str "to " (:goal target))
    (if mission (str "utkik → " mission) "to Desk")))

(defn popup-status-line
  [{:keys [provider model design? kind mission image extra-files target] :as st}]
  (let [p-tag (str (if provider (name provider) "auto")
                   (when model (str "/" model)))
        chips (remove nil?
                      [p-tag
                       (when design? "#design")
                       (when kind (str "#" (name kind)))
                       (when image "shot")
                       (when (seq extra-files) (str "+" (count extra-files) "f"))])
        t-label (popup-target-label st)
        non-desk? (and target (not= :desk (:kind target)))
        custom? (or provider model design? kind mission (seq extra-files))]
    (str t-label " [" (str/join " · " chips) "]  ·  "
         (when non-desk? "M-0 Desk  ")
         (if custom?
           "M-p prov  M-m model  M-d design  M-k mode  M-t mission  M-r reset  C-n send"
           "M-p provider  M-m model  M-d design  M-k mode  M-t mission  C-n send"))))

(defn- popup-refresh-status! []
  (when-let [st @popup]
    (tern.core/status! (popup-status-line st))))

(defn popup-target-desk! []
  (swap! popup assoc :target {:kind :desk})
  (popup-refresh-status!))

(defn popup-cycle-provider! []
  (swap! popup (fn [st]
                 (let [nxt (cycle-in popup-providers (:provider st))
                       allowed (set (get popup-models nxt [nil]))
                       m (when (contains? allowed (:model st)) (:model st))]
                   (assoc st :provider nxt :model m))))
  (popup-refresh-status!))

(defn popup-cycle-model! []
  (swap! popup (fn [st]
                 (let [ms (get popup-models (:provider st) [nil])]
                   (assoc st :model (cycle-in ms (:model st))))))
  (popup-refresh-status!))

(defn popup-toggle-design! []
  (swap! popup update :design? not)
  (popup-refresh-status!))

(defn popup-cycle-kind! []
  (swap! popup update :kind #(cycle-in popup-kinds %))
  (popup-refresh-status!))

(defn popup-cycle-mission! []
  (swap! popup (fn [st]
                 (let [ms (into [nil] (or (:missions st) []))]
                   (assoc st :mission (cycle-in ms (:mission st))))))
  (popup-refresh-status!))

(defn popup-attach-file! []
  (when-let [typed (some-> (t/read-line* "Attach file: ") str/trim not-empty)]
    (let [path (str/replace-first typed #"^~(?=/)" (System/getProperty "user.home"))
          path (if (str/starts-with? path "/") path (str (System/getProperty "user.dir") "/" path))]
      (if-not (.isFile (java.io.File. path))
        (t/message (str "no file: " path))
        (do (swap! popup update :extra-files #(vec (distinct (conj (vec %) path))))
            (popup-refresh-status!))))))

(defn popup-reset-opts! []
  (swap! popup assoc :provider nil :model nil :design? false :kind nil :mission nil :extra-files [] :target {:kind :desk})
  (popup-refresh-status!))

(defn popup-send!
  []
  (let [raw (popup-text)
        text (str/trim raw)
        {:keys [image extra-files target] :as st} @popup
        files (vec (remove nil? (concat (when image [image]) extra-files)))
        opts (popup-opts st)]
    (cond
      (:sending st) (t/message "sending...")
      (and (str/blank? text) (empty? files)) (t/message "write something first")
      :else
      (do (save-draft!)
          (swap! popup assoc :sending true)
          (t/message "sending...")
          (async! #(case (:kind target)
                     :ask (do ((pane 'answer!) (:thread target) (:ask target) text)
                              ((pane 'send!) (:thread target)))
                     :worker (say! text (:thread target) :popup (when (seq files) files) opts)
                     :goal (call! {:command :capture! :args (cond-> {:text text :origin :popup :goal (:goal target)}
                                                              (seq files) (assoc :images files))})
                     (cond
                       opts (say! text :router :popup (when (seq files) files) opts)
                       (seq files) (say! text :router :popup files)
                       :else (say! text :router :popup)))
                  (fn [_r]
                    (when image (swap! popup assoc :sent true :image nil))
                    (let [unchanged? (= (str/trim (popup-text)) text)]
                      (if unchanged?
                        (popup-quit! false)
                        (do (swap! popup assoc :sending false)
                            (save-draft!)
                            (t/message "Sent previous message; keeping your new edits")))))
                  (fn [e]
                    (swap! popup assoc :sending false)
                    (notify! "varv: not sent" (str (or (ex-message e) e) "\nThe popup kept your text."))))))))

(defn popup-close!
  []
  (if (:sending @popup)
    (t/message "still sending — wait a moment or C-c C-k to discard")
    (popup-quit! true)))

(defn popup-discard! [] (popup-quit! false))

(defn- in-normal
  [key f]
  (fn [] (if (= :normal (tern.core/mode)) (f) (tern.core/feed (tern.core/parse-key key)))))

(defn- fetch-popup-missions! []
  (future
    (try
      (when-let [st (utkik-client/state!)]
        (let [ids (->> (:missions st)
                       (remove :archived)
                       (map :id)
                       (take 10)
                       vec)]
          (t/post! #(when (and @popup (not (:done @popup)))
                      (swap! popup assoc :missions ids)))))
      (catch Throwable _ nil))))

(defn open-popup!
  []
  (let [f (java.io.File. (popup-draft-file))
        draft (if (.exists f) (slurp f) "")
        image (popup-image)
        target (inbox-selection-target)]
    (reset! popup {:saved draft :image image
                   :provider nil :model nil
                   :design? false :kind nil :mission nil :missions [] :extra-files []
                   :target target})
    (t/ex! "only")
    (when image
      (show-shot! image)
      (tern.core/split-below! popup-box-rows))
    (tern.core/scratch! popup-buf draft)
    (tern.core/readonly! false)
    (tern.core/set-lang! "markdown")
    (t/ex! "setlocal nostatus noeob glass cursor nocursorline echo")
    (t/wrap! true :local)
    (tern.core/set-cursor! (tern.core/buf-len))
    (when-not (= :insert (tern.core/mode)) (t/keys! "A")))
  (doseq [[k f] [["C-n" popup-send!] ["RET" (in-normal "RET" popup-send!)] ["ESC" (in-normal "ESC" popup-close!)]
                 ["C-c C-c" popup-close!] ["C-c C-k" popup-discard!]
                 ["M-0" popup-target-desk!] ["C-c 0" popup-target-desk!]
                 ["M-p" popup-cycle-provider!] ["C-c p" popup-cycle-provider!]
                 ["M-m" popup-cycle-model!] ["C-c m" popup-cycle-model!]
                 ["M-d" popup-toggle-design!] ["C-c d" popup-toggle-design!]
                 ["M-k" popup-cycle-kind!] ["C-c f" popup-cycle-kind!]
                 ["M-t" popup-cycle-mission!] ["C-c t" popup-cycle-mission!]
                 ["M-a" popup-attach-file!] ["C-c a" popup-attach-file!]
                 ["M-r" popup-reset-opts!] ["C-c r" popup-reset-opts!]]]
    (t/bind! [:buffer popup-buf] k f))
  (t/every! ::popup-draft 300 save-draft!)
  (t/add-hook! :quit ::popup-draft #(do (t/cancel! ::popup-shot)
                                      (when (and (handle-of popup-buf) (not (:done @popup)))
                                        (persist-draft! (popup-text))
                                        (tern.core/flush-writes! 1000))
                                      (drop-shot!)))
  (popup-refresh-status!)
  (fetch-popup-missions!)
  (future (try (load-varv!) (catch Throwable _ nil))))

(defonce docs (atom []))

(defcommand varv-docs "varv's Docs: the explainers and plans in the phone's Docs list, newest first." []
  (async! #(do (load-varv!) (require 'varv.docs) ((requiring-resolve 'varv.docs/listing) ((requiring-resolve 'varv.docs/roots))))
          (fn [ds]
            (reset! docs (vec ds))
            (show! "*varv docs*" (str/join "\n" (cons "varv docs"
                                                     (for [{:keys [title description path thread]} ds]
                                                       (str "* " (when thread (str thread " ")) title "\n  " description "\n  " path))))
                   "org" :glass true))))

(defn image-dirs [] [(expand-home (or (System/getenv "VARV_IMAGE_DIR") "~/Pictures/varv-images"))])

(defn batches []
  (->> (image-dirs)
       (mapcat (fn [d] (for [day (or (.listFiles (java.io.File. d)) []) :when (.isDirectory day)
                             b (or (.listFiles day) []) :when (.isDirectory b)] b)))
       (sort-by #(str (.getName (.getParentFile %)) "/" (.getName %)) #(compare %2 %1))))

(defn prompt-of [png]
  (let [f (java.io.File. (str/replace (str png) #"\.png$" ".edn"))]
    (when (.exists f) (:prompt (try (edn/read-string (slurp f)) (catch Throwable _ nil))))))

(defcommand varv-images "varv's generated images, newest batch first, inline." []
  (let [lines (vec (mapcat (fn [b]
                             (let [pngs (sort (filter #(str/ends-with? (.getName %) ".png") (.listFiles b)))]
                               (concat [(str "* " (.getName b))]
                                       (when-let [p (some-> (first pngs) prompt-of)] [(str "  " p)])
                                       (map #(str "  " %) pngs)
                                       [""])))
                           (batches)))
        {:keys [lines images commands]} (with-images lines 1)
        h (show! "*varv images*" (str/join "\n" (cons "varv images" lines)) "org" :glass true)]
    (tern.core/set-images! h (vec images))
    (send-images! commands)))

(defcommand varv-image-resend "Send every image again, as after the terminal window was replaced." []
  (reset! images-sent #{})
  (tern.core/invalidate)
  (t/message "images sent again on the next draw"))

(defn jump!
  [again]
  (when-let [{:keys [thread ask]} (:jump @inbox)]
    (let [st @inbox
          outline (= :outline (:view st))
          buf (if outline outline-buf thread-buf)
          vl (if outline (:outline-view st) (when (= thread (:thread-shown st)) (:thread-view st)))
          i (when (seq vl) (v/jump-index vl thread ask outline))
          found (and i (or (nil? ask) (v/ask-heading? (nth vl i) ask)))]
      (when (or found (not again))
        (swap! inbox dissoc :jump)
        (when (seq vl)
          (when-let [w (window-of buf)] (tern.core/select-window! (:index w)))
          (when i (goto-line! buf i))
          (tell-selection!))))))

(defn goto!
  [thread ask]
  (when thread
    (swap! inbox #(-> % (assoc :selected thread :jump {:thread thread :ask ask}) (dissoc :anchor)))
    (t/run-command "varv-inbox")
    (select! thread)))

(defn open-view!
  [s]
  (let [[verb a b] (str/split (str/trim (str s)) #"\s+")]
    (case verb
      "inbox" (t/run-command "varv-inbox")
      "router" (t/run-command "varv-router")
      "docs" (t/run-command "varv-docs")
      "images" (t/run-command "varv-images")
      "goto" (goto! a b)
      "worker" (do (goto! a nil) (open-worker! a))
      "popup" (open-popup!)
      (t/error-message "varv: no view" s))))

(def token-faces design/token-faces)
(def token-face-values design/token-face-values)
(def design-faces! design/design-faces!)

(defn start-from-env!
  []
  (when-let [s (or (System/getenv "TERN_VARV") (System/getenv "TERN_BBH"))]
    (try (design-faces!) (catch Exception e (t/error-message "varv: design tokens:" (ex-message e))))
    (t/post! #(open-view! s))))

(defn frontend?
  []
  (boolean (or (and (or (System/getenv "TERN_VARV") (System/getenv "TERN_BBH")) (not= "popup" (or (System/getenv "TERN_VARV") (System/getenv "TERN_BBH")))) @listener)))

(defn views
  []
  (when (frontend?)
    [{:id "inbox" :title "Inbox"} {:id "router" :title "Router"}
     {:id "docs" :title "Docs"} {:id "images" :title "Images"}]))

(def inbox-keys
  [["RET" "varv-inbox-ret"] ["." "varv-inbox-pick-recommended"] ["i" "varv-inbox-answer"] ["r" "varv-inbox-read"]
   ["s" "varv-inbox-send"] ["S" "varv-inbox-send-all"] ["C-n" "varv-inbox-send"] ["C-c C-k" "varv-inbox-clear"]
   ["A" "varv-inbox-approve"] ["m" "varv-inbox-read"] ["M" "varv-inbox-read-all"] ["U" "varv-inbox-unread"]
   ["D" "varv-inbox-dismiss"] ["a" "varv-inbox-archive"] ["e" "varv-inbox-edit"] ["x" "varv-inbox-cancel"] ["d" "varv-inbox-defer"] ["u" "varv-inbox-resume"]
   ["h" "varv-col-left"] ["l" "varv-col-right"] ["g o" "varv-inbox-goal"]
   ["R" "varv-router"] ["] t" "varv-inbox-next-waiting"] ["[ t" "varv-inbox-previous-waiting"]
   ["o" "varv-inbox-other-pane"] ["g v" "varv-inbox-toggle-view"] ["J" "varv-inbox-jjui"] ["g J" "varv-inbox-jjui-close"]
   ["g r" "varv-inbox-refresh"] ["g n" "varv-inbox-do-not-disturb"] ["g a" "varv-inbox-accept-all-followups"]
   ["g x" "varv-inbox-dismiss-all-followups"] ["g ?" "varv-inbox-help"] ["TAB" "varv-inbox-fold"]
   ["S-TAB" "varv-inbox-fold-all"] ["n" "varv-inbox-note"] ["q" "varv-inbox-quit"]])

(def list-keys
  [["." "varv-inbox-pick-recommended"] ["s" "varv-inbox-send"]
   ["j" "varv-threads-next"] ["k" "varv-threads-previous"] ["n" "varv-threads-next"] ["p" "varv-threads-previous"]
   ["<down>" "varv-threads-next"] ["<up>" "varv-threads-previous"]
   ["h" "varv-col-left"] ["l" "varv-col-right"] ["g o" "varv-inbox-goal"]
   ["] t" "varv-inbox-next-waiting"] ["[ t" "varv-inbox-previous-waiting"] ["o" "varv-inbox-other-pane"]
   ["TAB" "varv-inbox-other-pane"] ["i" "varv-inbox-answer"] ["RET" "varv-inbox-ret"] ["A" "varv-inbox-approve"]
   ["r" "varv-inbox-read"] ["m" "varv-inbox-read"] ["M" "varv-inbox-read-all"] ["U" "varv-inbox-unread"] ["D" "varv-inbox-dismiss"]
   ["a" "varv-inbox-archive"] ["e" "varv-inbox-edit"] ["d" "varv-inbox-defer"] ["x" "varv-inbox-cancel"] ["u" "varv-inbox-resume"] ["R" "varv-router"]
   ["J" "varv-inbox-jjui"] ["g J" "varv-inbox-jjui-close"] ["S" "varv-inbox-send-all"]
   ["C-n" "varv-inbox-send"] ["g r" "varv-inbox-refresh"] ["g n" "varv-inbox-do-not-disturb"]
   ["g v" "varv-inbox-toggle-view"] ["g a" "varv-inbox-accept-all-followups"] ["g x" "varv-inbox-dismiss-all-followups"]
   ["g ?" "varv-inbox-help"] ["q" "varv-inbox-quit"]])

(def map-keys
  [["j" "varv-map-next"] ["k" "varv-map-previous"] ["<down>" "varv-map-next"] ["<up>" "varv-map-previous"]
   ["h" "varv-col-left"] ["l" "varv-col-right"] ["o" "varv-col-right"] ["TAB" "varv-col-right"]
   ["RET" "varv-inbox-ret"] ["g o" "varv-inbox-goal"] ["g ?" "varv-inbox-help"] ["g r" "varv-inbox-refresh"]
   ["q" "varv-inbox-quit"]])

(def transcript-keys
  [["i" "varv-write"] ["a" "varv-write"] ["C-n" "varv-write"] ["TAB" "varv-transcript-fold"]
   ["RET" "varv-open-at-point"] ["g r" "varv-transcript-reload"] ["g x" "varv-open-at-point"]
   ["[ w" "varv-transcript-previous-worker"] ["] w" "varv-transcript-next-worker"]
   ["<paste>" "varv-write-paste"] ["o" "varv-inbox-other-pane"] ["q" "varv-transcript-quit"] ["g ?" "varv-inbox-help"]])

(defn- page-window
  []
  (let [here (tern.core/window)
        me (some #(when (= here (:index %)) %) (tern.core/windows))]
    (cond (current? compose-buf)
          (let [names (into {} (map (juxt :handle :name)) (tern.core/buffers))
                views (filter #(let [n (names (:buffer %))]
                                 (or (contains? @transcripts n) (#{thread-buf outline-buf} n)))
                              (tern.core/windows))]
            (or (some #(when (= (:y me) (+ (:y %) (:h %))) %) views) (first views) me))
          (current? list-buf) (or (detail-window) me)
          :else me)))

(defn- page! [n]
  (when-let [w (page-window)] (tern.core/scroll-window! (:index w) n)))

(defcommand varv-page-down "Page the view down (M-j), from the composer or the thread list too, as the Emacs composer's M-j; at the end it follows again." []
  (page! 1))
(defcommand varv-page-up "Page the view up (M-k), from the composer or the thread list too, as the Emacs composer's M-k." []
  (page! -1))

(def page-list-keys
  {"*varv docs*" [["RET" "varv-open-at-point"] ["g r" "varv-docs"] ["g ?" "varv-inbox-help"]]
   "*varv images*" [["RET" "varv-open-at-point"] ["g r" "varv-images"] ["g ?" "varv-inbox-help"]]})

(def page-keys
  [["M-j" "varv-page-down"] ["M-k" "varv-page-up"]])

(defcommand varv-inbox-help "The varv keys of this buffer." []
  (let [n (:name (t/buffer))
        ks (cond (= n map-buf) map-keys
                 (= n list-buf) list-keys
                 (#{"*varv docs*" "*varv images*"} n) (get page-list-keys n)
                 (str/starts-with? n "*varv ") (if (contains? @transcripts n) transcript-keys inbox-keys)
                 :else inbox-keys)
        ;; Group duplicate aliases pointing to the same command into one crisp row without internal varv-* names.
        grouped (reduce (fn [acc [k c]]
                          (if-let [i (first (keep-indexed #(when (= c (:cmd %2)) %1) acc))]
                            (update-in acc [i :keys] conj k)
                            (conj acc {:cmd c :keys [k]
                                       :doc (first (str/split-lines (:doc (get @t/commands c) "")))})))
                        [] (concat ks page-keys))
        q-counts (get-in @inbox [:sections :queue :counts])
        status-line (if q-counts
                      (format "%d need you · %d running · %d ready"
                              (:needs-you q-counts 0) (:running q-counts 0) (:ready q-counts 0))
                      (header-status (:header @inbox)))]
    (t/show-text! "*varv help*"
                  (str/join "\n"
                            (list* "varv keys  (q closes, j/k scrolls)"
                                   (str "status     " status-line)
                                   ""
                                   (for [{:keys [keys doc]} grouped]
                                     (format "%-11s %s" (str/join "/" (take 2 keys)) doc)))))
    (glass!)))

(defcommand varv-inbox-quit "Close the Inbox's views." []
  (close-transcript!)
  (doseq [n [map-buf list-buf thread-buf outline-buf]] (when-let [h (handle-of n)] (tern.core/kill-buffer! h)))
  (t/ex! "only"))

(defn bind-keys! []
  (doseq [b [outline-buf thread-buf]
          [k c] inbox-keys]
    (t/bind! [:buffer b] k c))
  (doseq [b [outline-buf thread-buf list-buf map-buf compose-buf "*varv docs*" "*varv images*"]
          [k c] page-keys]
    (t/bind! [:buffer b] k c))
  (doseq [n (range 1 10)
          b [outline-buf thread-buf list-buf]]
    (t/bind! [:buffer b] (str n) (str "varv-inbox-pick-" n)))
  (doseq [[k c] list-keys] (t/bind! [:buffer list-buf] k c))
  (doseq [[k c] map-keys] (t/bind! [:buffer map-buf] k c))
  (doseq [[k c] [["C-n" "varv-compose-send"] ["C-c C-c" "varv-compose-keep"] ["C-c C-k" "varv-compose-discard"]]]
    (t/bind! [:buffer compose-buf] k c))
  (transcript-keys! transcript-buf)
  (doseq [[b ks] page-list-keys, [k c] ks] (t/bind! [:buffer b] k c))
  (t/bind! [:normal] "SPC V" "varv-inbox" "varv inbox")
  (t/group! "SPC o b" "varv")
  (doseq [[k c l] [["SPC o b i" "varv-inbox" "Inbox"] ["SPC o b r" "varv-router" "Router"] ["SPC o b s" "varv-say" "Say to the Router"]
                   ["SPC o b d" "varv-docs" "Docs"] ["SPC o b m" "varv-images" "Images"] ["SPC o i" "varv-say" "Say to varv"]
                   ["SPC m r" "varv-router" "varv Router"] ["SPC m i" "varv-inbox" "varv Inbox"]]]
    (t/bind! [:normal] k c l)))

(defn transcript-keys! [name]
  (doseq [[k c] (concat transcript-keys page-keys)] (t/bind! [:buffer name] k c)))

(defn- list-below-detail?
  []
  (let [l (window-of list-buf)
        d (detail-window)]
    (and l d (> (:y l) (:y d)))))

(defn pane-rows
  "Rows for a Kaj pane of its own under this one, or nil: only a view stacked
  over the full width has a bottom part to give it; three columns do not."
  []
  (when (or (and (window-of compose-buf) (chat?)) (list-below-detail?))
    (inc (:list-rows @config))))

(defn sync-pane!
  []
  (when (and (:panes @config) (frontend?) (pair/available?))
    (pair/sync! :varv (pane-rows))))

(defn panes!
  [on]
  (swap! config assoc :panes (boolean on))
  (when-not on (pair/sync! :varv nil)))

(defn init! []
  (bind-keys!)
  (t/add-hook! :pair-closed ::panes (fn [owner] (when (and (= :varv owner) (frontend?)) (t/ex! "qa!"))))
  (t/every! ::panes 200 sync-pane!)
  (t/add-hook! :after-command ::follow #(follow-list!))
  (t/every! ::follow 150 #(do (follow-list!) (tell-selection!) (rewrap!)))
  (t/add-hook! :after-command ::selection tell-selection!)
  (t/add-hook! :startup ::env start-from-env!)
  (t/add-hook! :quit ::listener unlisten!)
  (control/view-source! :varv views open-view!))

(t/module! :varv "varv super's frontend: the Inbox, the Router's and Workers' transcripts, Docs and images." init!)
