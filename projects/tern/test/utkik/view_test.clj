(ns utkik-view-test
  "tern.utkik.view and tern.utkik.client, property tests; plain snabb runs
  them: snabb -cp src/clj test/utkik/view_test.clj (PROP_SEED replays,
  TERN_PBT_SCALE multiplies the trials)."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing run-tests]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [tern.utkik.client :as client]
            [tern.utkik.view :as v])
  (:import [java.net InetAddress ServerSocket]))

(defn- prop-seed [default]
  (or (some-> (System/getenv "PROP_SEED") parse-long) default))

(defn- prop-trials [n]
  (* n (max 1 (or (some-> (System/getenv "TERN_PBT_SCALE") parse-long) 1))))

(defn- holds? [n p default-seed]
  (let [r (tc/quick-check (prop-trials n) p {:seed (prop-seed default-seed)})]
    (is (:pass? r)
        (str "seed=" (:seed r) " shrunk=" (pr-str (get-in r [:shrunk :smallest]))
             " replay: PROP_SEED=" (:seed r) " snabb -cp src/clj test/utkik/view_test.clj"))
    r))

;; Generators: utkik serve's :sections read, swarm style. Each case draws
;; its own mix of sources (some longer than the five-letter tag), buckets,
;; card kinds and states, so a case can be all-agy, all-archived, card-free
;; or full of triage.

(def now-ms 1800000000000)

(def gen-word (gen/fmap str/join (gen/vector (gen/elements "abcdefghijklmnopqrstuvwxyzABCXYZ0123456789") 1 9)))

(def gen-text
  (gen/fmap #(str/join " " %) (gen/vector (gen/one-of [gen-word (gen/elements ["[x]" "*" "…" "a\nb" "  " "ünï"])]) 0 7)))

(def gen-source (gen/elements [:varv :agy :local :github :linear-issues :x]))

(def gen-bucket (gen/elements [:needs-decision :active :snoozed :quiet :archived]))

(def gen-status (gen/elements [:on-you :stuck :working :done :snoozed :quiet :archived]))

(defn- gen-card [kinds states]
  (gen/let [kind (gen/elements kinds)
            state (gen/elements states)
            text gen-text
            details (gen/one-of [(gen/return nil) gen-text])
            options (gen/vector gen-word 0 5)
            rec (gen/one-of [(gen/return nil) (gen/choose 1 6)])
            pick (gen/one-of [(gen/return nil) (gen/choose 1 6)])
            answer (gen/one-of [(gen/return nil) gen-text])]
    (cond-> {:kind kind :state state :text (str "Q " text) :options (if (= kind :triage) [] options)}
      details (assoc :details details)
      rec (assoc :recommended rec)
      (or pick answer) (assoc :draft (cond-> {} pick (assoc :option pick) answer (assoc :text (str "A " answer))))
      (= kind :approval) (assoc :stale-meta {:revision "abc123"} :evidence "/tmp/e")
      (= kind :triage) (assoc :why text :severity :low))))

(def gen-policy
  "One case's mix: which sources, buckets and card kinds exist at all."
  (gen/let [sources (gen/not-empty (gen/set gen-source))
            buckets (gen/not-empty (gen/set gen-bucket))
            kinds (gen/not-empty (gen/set (gen/elements [:choice :approval :triage :draft])))
            states (gen/not-empty (gen/set (gen/elements [:open :drafted :deferred :resolved :dismissed])))
            max-cards (gen/choose 0 4)]
    {:sources (vec sources) :buckets (vec buckets) :kinds (vec kinds) :states (vec states) :max-cards max-cards}))

(defn- gen-thread [{:keys [sources buckets kinds states max-cards]} i]
  (gen/let [source (gen/elements sources)
            bucket (gen/elements buckets)
            status gen-status
            title gen-text
            unread gen/boolean
            cards (gen/vector (gen-card kinds states) 0 max-cards)
            msgs (gen/one-of [(gen/return nil) (gen/vector (gen/hash-map :from (gen/elements [:you :them :W1]) :text gen-text) 0 3)])
            age-s (gen/choose 0 400000)
            agy (gen/one-of [(gen/return nil)
                             (gen/let [owner (gen/elements [nil :acp :kaj :detached])
                                       model (gen/one-of [(gen/return nil) gen-word])
                                       effort (gen/one-of [(gen/return nil) gen-word])
                                       mode (gen/one-of [(gen/return nil) gen-text])
                                       usage (gen/one-of [(gen/return nil)
                                                          (gen/hash-map :inputTokens gen/nat :outputTokens (gen/choose 0 90000))
                                                          (gen/hash-map :totalTokens (gen/one-of [gen/nat gen-word]))])]
                               (cond-> {} owner (assoc :owner owner) model (assoc :model model) effort (assoc :effort effort)
                                       mode (assoc :mode mode) usage (assoc :usage usage)))])
            cwd (gen/one-of [(gen/return nil) (gen/elements ["/w/a" "/w/b"]) (gen/fmap #(str "/w/" %) gen-word) gen-word])
            ;; obs names a thread kind:project, longer than the list's field.
            obs (gen/one-of [(gen/return nil) (gen/elements ["recurring:varv-super" "crash:utkik"])])
            project (gen/one-of [(gen/return nil) gen-word])]
    (cond-> {:id (str (name source) ":h" i) :handle (str (or obs (str/upper-case (subs (name source) 0 1))) i) :project project
             :source source :bucket bucket :status status :title title :unread unread
             :updated-at (str (java.time.Instant/ofEpochMilli (- now-ms (* 1000 age-s))))
             :cards (vec (map-indexed (fn [j c] (assoc c :short-id (str (inc j)))) cards))}
      msgs (assoc :messages (vec msgs))
      agy (assoc :meta {:agy agy})
      cwd (assoc :jump {:kind :agy :conversation (str "c" i) :cwd cwd}))))

(def gen-data
  (gen/let [policy gen-policy
            n (gen/choose 0 12)
            threads (apply gen/tuple (map #(gen-thread policy %) (range n)))
            cuts (gen/vector (gen/choose 0 12) 0 3)]
    ;; utkik's sections, with threads put in arbitrary sections: the view
    ;; groups by each thread's own bucket.
    (let [ts (vec threads)
          bounds (sort (distinct (concat [0 (count ts)] (map #(min % (count ts)) cuts))))]
      {:badge 0
       :sources (:sources policy)
       :sections (vec (for [[a b] (partition 2 1 bounds)]
                        {:bucket :active :title "x" :threads (subvec ts a b)}))})))

(defn- all-threads [data] (mapcat :threads (:sections data)))

(def reach
  "How often each rare case came up across the runs, for the reach claims."
  (atom {}))

(defn- saw! [k hit] (when hit (swap! reach update k (fnil inc 0))) true)

(defn- reached? [ks]
  (doseq [k ks] (is (pos? (get @reach k 0)) (str "reach claim missed: " k " in " (pr-str @reach)))))

;; The list.

(deftest list-shows-each-thread-once-in-group-order
  ;; Promise: the list shows every thread exactly once (archived ones only
  ;; when expanded), in needs-decision, active, snoozed, quiet, archived
  ;; order, each row exactly WIDTH columns wide; a blank line parts groups.
  (holds? 150
          (prop/for-all [data gen-data width (gen/choose 60 140) show gen/boolean]
            (let [{:keys [lines ids]} (v/list-lines data width now-ms show)
                  ts (all-threads data)
                  by-id (into {} (map (juxt :id identity)) ts)
                  shown (filter string? ids)
                  expect (set (map :id (if show ts (remove #(= :archived (:bucket %)) ts))))
                  groups (map #(v/group (:bucket (by-id %))) shown)]
              (and (= (count lines) (count ids))
                   (= (count shown) (count (set shown)))
                   (= expect (set shown))
                   (= shown (v/shown-ids data show))
                   (apply <= 0 (map v/group-order groups))
                   (every? (fn [[l id]] (or (not (string? id)) (= width (count l)))) (map vector lines ids))
                   ;; a group change among live rows has a blank line before it
                   (every? (fn [[[_ a] [l b]]]
                             (or (not (string? a)) (not (string? b))
                                 (= (v/group (:bucket (by-id a))) (v/group (:bucket (by-id b))))))
                           (partition 2 1 (map vector lines ids)))
                   (= (boolean (some #(= :archived (:bucket %)) ts)) (boolean (some #{:archived} ids))))))
          20261219))

(deftest row-carries-the-thread's-marks
  ;; Promise: a row shows the unseen dot, the status glyph, the source tag,
  ;; the handle and the open card counts.
  (holds? 150
          (prop/for-all [data gen-data]
            (every? (fn [t]
                      (let [l (v/row-line t 120 now-ms)
                            open (filter #(#{:open :drafted :deferred} (:state %)) (:cards t))
                            tri (count (filter #(= :triage (:kind %)) open))
                            dec (- (count open) tri)]
                        (and (= (if (:unread t) "•" " ") (subs l 0 1))
                             (= (v/glyphs (:status t)) (subs l 1 2))
                             (str/includes? l (v/source-tag (:source t)))
                             (str/includes? l (:handle t))
                             (= (pos? dec) (boolean (re-find (re-pattern (str " " dec "\\?")) l)))
                             (= (pos? tri) (boolean (re-find (re-pattern (str " " tri "t ")) l))))))
                    (all-threads data)))
          7))

(deftest filter-partitions-the-threads
  ;; Promise: the source filter only ever hides threads; the four filter
  ;; positions cover every varv, agy and local thread, and f comes back to
  ;; all after a full cycle.
  (holds? 120
          (prop/for-all [data gen-data]
            (let [ids (fn [d] (set (map :id (all-threads d))))
                  all (ids data)
                  per (into {} (for [s [:varv :agy :local]] [s (ids (v/filter-source data s))]))]
              (and (= all (ids (v/filter-source data nil)))
                   (every? (fn [[s xs]] (and (every? all xs) (every? #(str/starts-with? % (str (name s) ":")) xs))) per)
                   (= (set (map :id (filter #(#{:varv :agy :local} (:source %)) (all-threads data))))
                      (reduce into #{} (vals per)))
                   (not-any? #(empty? (:threads %)) (:sections (v/filter-source data :agy)))
                   (= nil (nth (iterate v/next-filter nil) (count v/filters))))))
          11))

(deftest long-handles-stay-distinguishable
  ;; Promise: two obs threads never look the same in the list, however
  ;; narrow its pane: the handle keeps what kind of trouble it is and where.
  ;; The vocabulary is fixed: obs's kinds and this repo's projects.
  (holds? 150
          (prop/for-all [hs (gen/set (gen/fmap (fn [[k p]] (str k ":" p))
                                               (gen/tuple (gen/elements ["recurring" "crash" "oom" "failed-unit"])
                                                          (gen/elements ["varv-super" "varv" "utkik" "tern" "segel" "second-brain"])))
                                     {:min-elements 2 :max-elements 24})
                         width (gen/choose 60 140)]
            (let [row #(v/row-line {:id (str "obs:" %) :handle % :source :obs :status :stuck :title "same title"} width now-ms)]
              (saw! :handle-cut (some #(< (quot width 4) (count %)) hs))
              (and (= (count hs) (count (set (map row hs))))
                   (every? #(= width (count (row %))) hs)
                   (every? #(or (< (quot width 4) (count %)) (str/includes? (row %) %)) hs))))
          13)
  (reached? [:handle-cut]))

(deftest search-keeps-exactly-the-matches
  ;; Promise: searching for part of a thread's handle, title or project
  ;; shows that thread in any case; everything shown matches; typing more
  ;; never brings a thread back; an empty search shows all. Oracle: the text
  ;; is cut from a thread that must then be found.
  (holds? 200
          (prop/for-all [data gen-data which gen/nat field (gen/elements [:handle :title :project])
                         from gen/nat len (gen/choose 1 6) upper gen/boolean other gen-text]
            (let [ts (vec (all-threads data))
                  t (when (seq ts) (ts (mod which (count ts))))
                  words (str/trim (str/replace (str (field t)) #"\s+" " "))
                  a (if (= "" words) 0 (mod from (count words)))
                  cut (subs words a (min (count words) (+ a len)))
                  q ((if upper str/upper-case str/lower-case) cut)
                  ids (fn [q] (set (map :id (all-threads (v/filter-text data q)))))
                  low #(str/lower-case (str/replace (str %) #"\s+" " "))
                  hit? (fn [q t] (some #(str/includes? (low (% t)) (low (str/trim q))) [:handle :title :project]))]
              (saw! [:searched field] (and t (not (str/blank? q))))
              (saw! :search-hides (< 0 (count (ids q)) (count ts)))
              (and (= data (v/filter-text data nil) (v/filter-text data "  "))
                   (or (nil? t) (contains? (ids q) (:id t)))
                   (every? (fn [q] (= (ids q) (set (map :id (filter #(hit? q %) ts))))) [q other])
                   (every? (ids q) (ids (str q other)))
                   (not-any? #(empty? (:threads %)) (:sections (v/filter-text data (str "x" other)))))))
          14)
  (reached? [[:searched :handle] [:searched :title] [:searched :project] :search-hides]))

;; Cards.

(deftest picking-means-a-card-with-options
  ;; Promise: 1-9 and . go to a card utkik lets you pick on (a choice or
  ;; draft with options): the one under the cursor, else the thread's
  ;; first. An approval above it does not take the key.
  (holds? 200
          (prop/for-all [data gen-data at gen/nat]
            (every? (fn [t]
                      (let [open (vec (filter #(#{:open :drafted :deferred} (:state %)) (:cards t)))
                            ok? #(boolean (and (#{:choice :draft} (:kind %)) (seq (:options %))))
                            under (when (seq open) (get open (mod at (inc (count open)))))
                            got (v/pick-card t (when under [(:short-id under) (:kind under)]))]
                        (saw! :approval-first (and (= :approval (:kind (first open))) (some ok? open)))
                        (saw! :no-options-first (and (seq open) (not= :approval (:kind (first open))) (not (ok? (first open))) (some ok? open)))
                        (saw! :pick-under-cursor (and under (ok? under) (not= under (first (filter ok? open)))))
                        (cond (and under (ok? under)) (= got (:short-id under))
                              (some ok? open) (= got (:short-id (first (filter ok? open))))
                              :else (nil? got))))
                    (all-threads data)))
          15)
  (reached? [:approval-first :no-options-first :pick-under-cursor]))

(deftest due-is-a-date-or-absent
  ;; Promise: a triage card says when it is due only when it knows: cards
  ;; stored with the old boolean :due show no due, or their :due-at's day.
  (holds? 150
          (prop/for-all [due (gen/elements [::none nil true true false "" "  " "tomorrow" "2027-01-02"])
                         day (gen/one-of [(gen/return nil) (gen/choose 0 20000)])
                         ms (gen/choose 0 86399999)]
            (let [card (cond-> {:short-id "1" :kind :triage :state :open :text "Q" :why "w"}
                         (not= ::none due) (assoc :due due)
                         day (assoc :due-at (+ ms (* 86400000 day))))
                  shown (some #(second (re-find #" · due (.*?)  a accept" %)) (v/card-lines card 72))]
              (saw! :legacy-due (true? due))
              (saw! :legacy-due-dated (and (true? due) day))
              (= shown (cond (#{"tomorrow" "2027-01-02"} due) due
                             day (str (java.time.LocalDate/ofEpochDay day))))))
          16)
  (reached? [:legacy-due :legacy-due-dated]))

;; The outline of a large inbox.

(def groups-order [:needs-decision :active :snoozed :quiet :archived])

(def gen-crowd
  "An inbox of up to 1000 bare threads: a share of buckets, unread and
  on-you threads per case, sizes around the outline's page and large."
  (gen/let [n (gen/frequency [[2 (gen/elements [0 1 (dec v/outline-page) v/outline-page (inc v/outline-page)])]
                              [1 (gen/choose 0 400)] [3 (gen/return 1000)]])
            buckets (gen/one-of [(gen/return groups-order) (gen/vector (gen/elements groups-order) 1 5)])
            unread-in (gen/elements [1 2 7 5000])
            on-you-in (gen/elements [1 9 5000])
            salt (gen/choose 0 1000)]
    {:sections [{:bucket :active
                 :threads (vec (for [i (range n) :let [k (+ salt (* 7919 i))]]
                                 {:id (str "varv:T" i) :handle (str "T" i) :source :varv :title "t" :cards []
                                  :bucket (buckets (mod (quot k 3) (count buckets)))
                                  :unread (zero? (mod k unread-in))
                                  :status (if (zero? (mod (quot k 5) on-you-in)) :on-you :quiet)}))}]}))

(defn- outline-shows
  "The outline's thread ids and {group threads-left-out}, read back from its lines."
  [groups limits]
  (let [lines (v/outline-lines groups {:now now-ms :cols 80 :limits limits})
        ki (v/key-index (mapcat :threads groups))
        tops (filter #(= 1 (:level %)) (v/outline lines))]
    {:ids (vec (keep #(ki (:key %)) tops))
     :rest (into {} (keep (fn [h] (when-let [g (v/rest-group (:key h))]
                                    [g (parse-long (second (re-find #"^\* [A-Z-]+ (\d+) more" (nth lines (:line h)))))])))
                 tops)
     :headings (count tops)}))

(deftest outline-stays-small-and-hides-nothing-silently
  ;; Promise: gv lays out at most a page of threads per group, however many
  ;; there are; what may need you comes first, each group says how many it
  ;; leaves out, the selected thread always shows, and RET on that heading
  ;; reaches every thread a page at a time, then folds them away again.
  (holds? 25
          (prop/for-all [data gen-crowd pick (gen/choose 0 999)]
            (let [ts (all-threads data)
                  by-group (group-by #(v/group (:bucket %)) ts)
                  pin (when (seq ts) (:id (nth ts (mod pick (count ts)))))
                  at (fn [limits] (v/outline-groups data {:limits limits :pin pin}))
                  first-look (outline-shows (at nil) nil)
                  shown (set (:ids first-look))
                  loud? #(or (#{:needs-decision :active} (:bucket %))
                             (and (not= :archived (:bucket %)) (or (:unread %) (= :on-you (:status %)))))
                  hidden (fn [g l] (some #(when (= g (:group %)) (:hidden %)) (at l)))
                  walk (fn [g] (map #(hidden g %) (iterate #(v/more-limits % (at %) g) {})))]
              (saw! :thousand (= 1000 (count ts)))
              (saw! :page-overflows (some (fn [[_ g]] (< v/outline-page (count (filter loud? g)))) by-group))
              (saw! :quiet-hidden (some #(and (= :quiet (:bucket %)) (not (loud? %))) ts))
              (saw! :pin-past-page (and pin (not (contains? (set (:ids (outline-shows (v/outline-groups data {}) nil))) pin))))
              (and (or (nil? pin) (contains? shown pin))
                   (every? (fn [[g gts]]
                             (let [in (filter (comp shown :id) gts)
                                   loud (filter loud? gts)
                                   steps (inc (quot (count gts) v/outline-page))
                                   left (take (+ 2 steps) (walk g))]
                               (and (= (count (remove (comp shown :id) gts)) (get (:rest first-look) g 0))
                                    (<= (count in) (inc v/outline-page))
                                    (if (<= (count loud) v/outline-page)
                                      (= (set (map :id loud)) (disj (set (map :id in)) (when-not (some #(= pin (:id %)) loud) pin)))
                                      (every? #(or (loud? %) (= pin (:id %))) in))
                                    (some zero? left)
                                    (every? (fn [[a b]] (or (zero? a) (and (< b a) (<= (- a b) (inc v/outline-page))))) (partition 2 1 left)))))
                           by-group))))
          17)
  (reached? [:thousand :page-overflows :quiet-hidden :pin-past-page]))

(deftest rest-headings-collapse-again
  ;; Promise: RET on a rest heading with nothing left to show puts the
  ;; group back as it was first.
  (holds? 25
          (prop/for-all [data gen-crowd g (gen/elements [:decide :active :snoozed :quiet :archived])]
            (let [look #(outline-shows (v/outline-groups data {:limits %}) %)
                  hidden (fn [l] (or (some #(when (= g (:group %)) (:hidden %)) (v/outline-groups data {:limits l})) 0))
                  open (->> (iterate #(v/more-limits % (v/outline-groups data {:limits %}) g) {})
                            (drop-while (comp pos? hidden))
                            first)]
              (saw! :opened (seq open))
              (or (empty? open)
                  (and (= 0 (get (:rest (look open)) g))
                       (= (look nil) (look (v/more-limits open (v/outline-groups data {:limits open}) g)))))))
          18)
  (reached? [:opened]))

;; A thread's outline, read back.

(def all-limits "Every group whole." (zipmap [:decide :active :snoozed :quiet :archived] (repeat 100000)))

(defn- whole-outline
  "[threads lines]: every thread of DATA in the outline's order, and the outline."
  [data cols]
  (let [groups (v/outline-groups data {:limits all-limits})]
    [(mapcat :threads groups) (v/outline-lines groups {:now now-ms :cols cols})]))

(defn- card-lines-of
  "[short-id kind first-line end] of each open card, by reading the outline."
  [lines]
  (for [h (v/outline lines) :when (:card h)] [(first (:card h)) (second (:card h)) (:line h) (:end h)]))

(deftest outline-reads-back-the-thread
  ;; Promise: every line of a thread's outline leads back to that thread,
  ;; each line under a card leads to that card, its options number 1..N with
  ;; the recommended and picked marks on the right ones, and the outline
  ;; shows exactly the live cards. Round trip: data -> lines -> outline.
  (holds? 150
          (prop/for-all [data gen-data cols (gen/choose 40 100)]
            (let [[ts lines] (whole-outline data cols)
                  ki (v/key-index ts)
                  thread-of-line (vec (mapcat (fn [t] (repeat (count (v/thread-lines t {:now now-ms :cols cols})) (:id t))) ts))
                  cards (mapcat v/open-cards ts)]
              (saw! :long-source (some #(< 5 (count (name (:source %)))) ts))
              (saw! :picked-is-recommended (some #(and (:recommended %) (= (:recommended %) (get-in % [:draft :option]))) cards))
              (saw! :every-card-kind (= #{:choice :approval :triage :draft} (set (map :kind cards))))
              (saw! :hidden-card (some #(#{:resolved :dismissed} (:state %)) (mapcat :cards ts)))
              (and (= (set (map :id (all-threads data))) (set (map :id ts)))
                   (= (count lines) (count thread-of-line))
                   ;; distinct threads keep distinct keys, so headings lead back
                   (= (count ts) (count ki))
                   (every? (fn [i] (= (thread-of-line i) (ki (v/thread-at lines i)))) (range (count lines)))
                   (every? (fn [t]
                             (let [tl (v/thread-lines t {:now now-ms :cols cols})
                                   live (filter #(#{:open :drafted :deferred} (:state %)) (:cards t))
                                   found (card-lines-of tl)]
                               (and (= (map :short-id live) (map first found))
                                    (= (map :kind live) (map second found))
                                    (every? (fn [[sid kind a b]]
                                              (and (every? #(= [sid kind] (v/card-at tl %)) (range a b))
                                                   (let [c (v/card-by-id t sid)
                                                         n (count (:options c))
                                                         opts (keep #(v/option-at (tl %)) (range a b))
                                                         rec (:recommended c)
                                                         pick (get-in c [:draft :option])]
                                                     (and (= (range 1 (inc n)) opts)
                                                          (every? (fn [i]
                                                                    (let [l (tl (+ a i))]
                                                                      (and (= (= i rec) (str/includes? l "(recommended)"))
                                                                           (= (= i pick) (str/includes? l "<- picked")))))
                                                                  (range 1 (inc n)))))))
                                            found)
                                    (every? #(nil? (v/card-at tl %)) (range 0 (if-let [f (first found)] (nth f 2) (count tl)))))))
                           ts))))
          20261220)
  (reached? [:long-source :picked-is-recommended :every-card-kind :hidden-card]))

(deftest folds-hide-whole-subtrees
  ;; Promise: folding hides exactly the subtrees of the folded headings and
  ;; nothing else; no fold is the identity; every visible line maps to its
  ;; source line in order.
  (holds? 120
          (prop/for-all [data gen-data split gen/boolean pick (gen/vector gen/boolean 0 40)]
            (let [[_ lines] (whole-outline data 72)
                  o (v/outline lines)
                  folded (set (concat (map :key (keep-indexed (fn [i h] (when (get pick i) h)) o))
                                      (v/default-folds lines split)))
                  {vl :lines src :src} (v/fold-view lines folded)
                  hidden (set (for [h o :when (folded (:key h)) i (range (inc (:line h)) (:end h))] i))]
              (and (= {:lines lines :src (vec (range (count lines)))} (v/fold-view lines #{}))
                   (= (count vl) (count src))
                   (apply < -1 src)
                   (= (set src) (set (remove hidden (range (count lines)))))
                   (every? (fn [[l i]] (or (= l (lines i)) (= l (str (lines i) " …")))) (map vector vl src))
                   (every? #(str/ends-with? % "/Details") (v/default-folds lines true)))))
          5))

;; RET's plan for a jump (a pure data table of utkik's :jump kinds).

(deftest jump-plans
  (let [tabs [{:id 7 :title "agy af1f477c"} {:id 9 :title "zsh"}]
        no-agy [{:id 1 :title "skal"} {:id 2 :title "utkik"}]
        av-tabs [{:id 1 :title "skal"} {:id 6 :title "Antigravity CLI · Old Chat"} {:id 9 :title "zsh"}]]
    (is (= [:varv "T5"] (v/jump-action {:kind :varv-thread :thread "T5"} {:varv? true})))
    (is (= :message (first (v/jump-action {:kind :varv-thread :thread "T5"} {:varv? false}))))
    (is (= [:kaj-agy 1 7 "af1f477c-71e2"] (v/jump-action {:kind :agy :conversation "af1f477c-71e2"} {:tabs tabs})))
    ;; Any existing agy tab is reused and switched to the requested conversation.
    (is (= [:kaj-agy 1 7 "b0x"] (v/jump-action {:kind :agy :cwd "/w" :conversation "b0x"} {:tabs tabs})))
    (is (= [:kaj-agy 2 6 "b0x"] (v/jump-action {:kind :agy :cwd "/w" :conversation "b0x"} {:tabs av-tabs})))
    ;; When no agy tab exists, open a new agy tab in Agent View.
    (is (= [:kaj-agy-new "/w" "b0x"] (v/jump-action {:kind :agy :cwd "/w" :conversation "b0x"} {:tabs no-agy})))
    (is (= [:url "https://x"] (v/jump-action {:kind :url :url "https://x"} {})))
    (is (= :message (first (v/jump-action nil {}))))
    ;; A matching agy pane wins; a non-agy :kaj-pane falls back to a live agy tab
    ;; when one exists, or :kaj-select when no agy tab exists (never typing into zsh).
    (is (= [:kaj-agy 1 7 "af1f477c"] (v/jump-action {:kind :agy :kaj-pane "9" :conversation "af1f477c"} {:tabs tabs})))
    (is (= [:kaj-select 2] (v/jump-action {:kind :agy :kaj-pane "9" :conversation "zz"} {:tabs [{:id 1 :title "skal"} {:id 9 :title "zsh"}]})))
    (is (= [:kaj-agy 1 7 "zz"] (v/jump-action {:kind :agy :kaj-pane "8" :conversation "zz"} {:tabs (assoc-in tabs [0 :pair_id] 8)})))
    (is (= [:kaj-agy 1 7 "af1f477c"] (v/jump-action {:kind :agy :kaj-pane "4" :conversation "af1f477c"} {:tabs tabs})))
    (is (= [:kaj-agy 2 6 "zz"] (v/jump-action {:kind :agy :kaj-pane "6" :conversation "zz"} {:tabs av-tabs})))))

(deftest agy-tab-and-screen-classification
  (is (v/agy-tab? {:title "agy"}))
  (is (v/agy-tab? {:title "agy af1f477c"}))
  (is (v/agy-tab? {:title "Antigravity CLI · Bazel"}))
  (is (v/agy-tab? {:title "⚑ 2 · Antigravity CLI · Bazel"}))
  (is (not (v/agy-tab? {:title "skal"})))
  (is (not (v/agy-tab? {:title "agym"})))
  (is (= :agent-view-list (v/agy-screen-state " ◆ Agent View  · ● server\n ? all keys · alt+] chat")))
  (is (= :agent-view-chat (v/agy-screen-state " ◆ Agent View  · ● server\n ? all keys · alt+[ list")))
  (is (= :agent-view-search (v/agy-screen-state " ◆ Agent View  · ● server\n Search: Type to search…\n ↑/↓ move · esc clear")))
  (is (= :chat (v/agy-screen-state "? for shortcuts   Gemini Neon · high")))
  (is (= :chat (v/agy-screen-state "esc to cancel   auto · Gemini Neon · high")))
  (is (= :other (v/agy-screen-state "λ guix\n")))
  (is (= "gemini-4-neon" (v/agy-model-id "Gemini Neon")))
  (is (= "custom-model" (v/agy-model-id "custom-model")))
  (is (nil? (v/agy-model-id "default")))
  (let [ls (v/thread-lines {:id "agy:1" :source :agy :bucket :active :status :working :title "T"
                            :final "hello\n\n> running: read_file" :final-from "agy (streaming)"}
                           {:now 0 :cols 80})]
    (is (some #(= "** Live output from agy" %) ls))
    (is (some #(str/includes? % "hello") ls))))

;; The agy tag and where a new agy thread starts.

;; What a and x do to a thread that is not a triage card.

(deftest leaving-asks-before-it-costs-someone
  ;; Promise: a key press alone never stops work or drops a decision someone
  ;; waits on; an alert always leaves at once; cancel reaches only running work.
  (reset! reach {})
  (holds? 200
          (prop/for-all [source (gen/elements [:varv :agy :local :ticket :obs])
                         work-state (gen/elements [:queued :working :waiting :done :failed nil])
                         badge (gen/choose 0 3)
                         want (gen/elements [:archive :cancel])]
            (let [t {:id (str (name source) ":T1") :source source :work-state work-state :badge badge}
                  {:keys [command args ask]} (v/way-out t want)
                  stops (contains? #{:cancel! :stop-ticket!} command)
                  drops (boolean (:dismiss args))]
              (saw! :stops stops)
              (saw! :drops drops)
              (saw! :alert (and (= :obs source) (pos? badge)))
              (and (= (some? ask) (or stops drops))
                   (or (not stops) (and (= :cancel want) (contains? #{:queued :working :waiting} work-state)))
                   (or stops (= :archive! command))
                   (if (= :obs source) (nil? ask) (or stops (= drops (pos? badge)))))))
          42)
  (reached? [:stops :drops :alert]))

(deftest agy-tag-names-who-drives-the-thread
  ;; Promise: an agy thread's heading shows who drives it and its model,
  ;; on one line, while its handle and title stay where they were; a
  ;; thread with no :meta :agy has no tag.
  (holds? 200
          (prop/for-all [data gen-data]
            (every? (fn [t]
                      (let [m (get-in t [:meta :agy])
                            tag (v/agy-tag t)
                            line (v/title-line t now-ms)
                            bare (v/title-line (dissoc t :meta) now-ms)]
                        (saw! :tagged (some? tag))
                        (saw! :tokens (some-> tag (str/includes? " tok")))
                        (and (if (nil? m) (nil? tag) true)
                             (or (nil? tag) (and (str/includes? line tag) (not (str/includes? tag "\n")) (<= (count tag) 40)))
                             (if-let [o (:owner m)] (str/starts-with? (str tag) (name o)) true)
                             (if (and (:model m) (not (:owner m))) (str/starts-with? (str tag) (subs (:model m) 0 1)) true)
                             (str/starts-with? line (first (str/split bare #"  " 2))))))
                    (all-threads data)))
          11)
  (reached? [:tagged :tokens]))

(deftest agy-dirs-offer-here-then-each-thread-dir-once
  ;; Promise: the directory choice for a new agy thread starts with where
  ;; Tern runs, then offers every absolute directory a thread ran in, newest
  ;; first, never twice and never a relative one.
  (holds? 150
          (prop/for-all [data gen-data here (gen/elements ["/home/me" "/w/a" "rel"])]
            (let [ds (v/agy-dirs data here)
                  cwds (keep #(get-in % [:jump :cwd]) (all-threads data))
                  newest (->> (all-threads data) (filter #(some-> (get-in % [:jump :cwd]) (str/starts-with? "/")))
                              (sort-by :updated-at #(compare %2 %1)) first)]
              (saw! :relative (some #(not (str/starts-with? % "/")) cwds))
              (saw! :repeated (not= (count cwds) (count (distinct cwds))))
              (and (= ds (distinct ds))
                   (every? #(str/starts-with? % "/") ds)
                   (= (set ds) (set (filter #(str/starts-with? % "/") (cons here cwds))))
                   (if (str/starts-with? here "/") (= here (first ds)) true)
                   (if (and newest (not (str/starts-with? here "/"))) (= (get-in newest [:jump :cwd]) (first ds)) true))))
          12)
  (reached? [:relative :repeated]))

;; The client, against a loopback stand-in for utkik serve: a real socket
;; speaking the one-line EDN protocol (the external transport seam).

(defn- stand-in!
  "Serves one connection on a free loopback port and answers its request
  with (RESPOND request). Returns [port seen-atom]."
  [respond]
  (let [ss (ServerSocket. 0 50 (InetAddress/getLoopbackAddress))
        seen (atom [])]
    (future
      (with-open [ss ss
                  s (.accept ss)
                  in (io/reader (.getInputStream s))
                  out (io/writer (.getOutputStream s))]
        (let [req (edn/read-string (.readLine in))]
          (swap! seen conj req)
          (.write out (str (pr-str (respond req)) "\n"))
          (.flush out))))
    [(.getLocalPort ss) seen]))

(deftest client-round-trips-requests
  ;; Promise: call! sends exactly {:command :args :token :id} on one line,
  ;; using the dir's token, and returns the daemon's reply unchanged.
  (let [dir (str (java.nio.file.Files/createTempDirectory "utkik-client" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (holds? 25
            (prop/for-all [cmd (gen/elements [:sections :read :answer! :register-view! :new-thread!])
                           args (gen/map gen/keyword (gen/one-of [gen/small-integer gen-word (gen/vector gen-word 0 3)]) {:max-elements 4})
                           token gen-word
                           reply (gen/one-of [(gen/fmap (fn [x] {:ok x}) (gen/vector gen-word 0 4))
                                              (gen/return {:error :forbidden :message "bad token"})])]
              (let [[port seen] (stand-in! (constantly reply))]
                (spit (io/file dir "port") (str port "\n"))
                (spit (io/file dir "token") (str token "\n"))
                (let [got (client/call! dir cmd args)
                      req (first @seen)]
                  (and (= reply got)
                       (= #{:command :args :token :id} (set (keys req)))
                       (= cmd (:command req))
                       (= args (:args req))
                       (= (or (System/getenv "UTKIK_TOKEN") token) (:token req))))))
            3))
  (testing "no port file means the daemon is down"
    (is (= :down (:error (ex-data (try (client/call! "/nonexistent-utkik" :sections {}) (catch Exception e e))))))))

(deftest data-dir-precedence
  (is (= "/d" (client/data-dir {"UTKIK_DATA_DIR" "/d" "XDG_DATA_HOME" "/x"})))
  (is (= "/x/utkik" (client/data-dir {"XDG_DATA_HOME" "/x"})))
  (is (str/ends-with? (client/data-dir {}) "/.local/share/utkik")))

(deftest ticket-badges-and-policy-mode
  (let [neon-t {:id "ticket:U4" :handle "U4" :source :ticket :bucket :needs-decision :status :on-you
                :title "Control plane" :updated-at (str (java.time.Instant/ofEpochMilli now-ms))
                :meta {:ticket {:id "U4" :phase :awaiting-design-approval :executor :agy :spec-sha "abcdef123456"}}
                :cards []}
        opus-t {:id "ticket:U4.1" :handle "U4.1" :source :ticket :bucket :working :status :working
                :title "Outbox" :updated-at (str (java.time.Instant/ofEpochMilli now-ms))
                :meta {:ticket {:id "U4.1" :parent "U4" :phase :implementing :executor :varv :spec-sha "abcdef123456"}}
                :cards []}
        data {:badge 1 :sections [{:bucket :needs-decision :threads [neon-t]} {:bucket :working :threads [opus-t]}]}
        {:keys [lines]} (v/list-lines data 70 now-ms false {:accept-mode :observe})]
    (is (some #(str/includes? % "[NEON]") lines))
    (is (some #(str/includes? % "[OPUS]") lines))
    (is (str/includes? (last lines) "mode:observe"))
    (is (str/includes? (v/title-line neon-t now-ms) "NEON awaiting-design-approval spec:abcdef12"))
    (is (str/includes? (v/title-line opus-t now-ms) "OPUS implementing <-U4 spec:abcdef12"))))

(let [{:keys [fail error]} (run-tests 'utkik-view-test)]
  (when (pos? (+ fail error)) (System/exit 1)))