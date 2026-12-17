(ns vimium-cljs.vomnibar-props-test
  "Properties of the Vomnibar view (vomnibar/step) over generated tabs, history, bookmarks,
  queries and orders of keys, frames and candidate reads."
  (:require [cljs.test :refer [deftest is testing]]
            [clojure.string :as str]
            [clojure.test.check.clojure-test :refer-macros [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [vimium-cljs.rank :as rank]
            [vimium-cljs.vomnibar :as v]))

(def now 1800000000000)
(def own-prefix "chrome-extension://me/")
(def opts {:engines {"g" {:name "Google" :url "https://g/?q=%s"}} :search-url "https://s/?q="})
(def words ["hacker" "news" "notes" "clojure" "docs" "git" "hub" "mail" "vim" "tube"])
(def hosts ["news.example" "notes.example" "clojure.org" "github.com" "mail.example" "vim.org"])

(def gen-page
  (gen/frequency
   [[7 (gen/let [title (gen/fmap #(str/join " " %) (gen/vector (gen/elements words) 0 3))
                 host (gen/elements hosts)
                 path (gen/elements ["" "a" "b/c" "docs" "x?y=1" "#top" "a/#sec"])]
         {:title title :url (str "https://" host "/" path)})]
    [1 (gen/let [title (gen/elements ["Vomnibar" "Settings" "Help"])
                 page (gen/elements ["ui.html" "options.html" "panel.html"])]
         {:title title :url (str own-prefix page)})]]))

(def gen-cands
  "Candidates as the page prepares them from what Chrome reports: non-empty picks,
  own-prefixed URLs, random cur (incl. nil), and shuffled recency."
  (gen/let [tabs (gen/vector gen-page 0 12)
            history (gen/vector gen-page 0 30)
            bookmarks (gen/vector gen-page 0 8)
            ages (gen/vector (gen/choose 0 (* 1000 60 60 24 90)) 50)
            visits (gen/vector (gen/choose 0 40) 50)
            cur-idx (gen/one-of [(gen/return nil) (gen/choose 0 11)])
            rec-keys (gen/vector (gen/choose 0 100) 12)
            pick-count (gen/choose 0 5)
            pick-words (gen/vector (gen/elements words) 5)]
    (let [tabs (vec (map-indexed (fn [i p] (assoc p :id (inc i) :windowId 1 :lastAccessed (- now (nth ages i)))) tabs))
          recency (mapv :id (sort-by (fn [t] (nth rec-keys (mod (:id t) 12))) tabs))
          cur (when (and cur-idx (seq tabs)) (nth tabs (mod cur-idx (count tabs))))
          hist (vec (map-indexed (fn [i p] (assoc p :type "history" :time (- now (nth ages (mod i 50))) :visits (nth visits (mod i 50))))
                                 history))
          bms (vec (map-indexed (fn [i p] (assoc p :type "bookmark" :added i)) bookmarks))
          picks (into {} (for [i (range (min pick-count (count hist)))
                               :let [p (nth hist i)]]
                           [(rank/pick-key (:url p)) {:n (inc (mod i 4)) :t (- now (nth ages i)) :q [(nth pick-words i)]}]))]
      (with-meta
        (v/candidates
         {:tabs tabs
          :recency recency
          :cur cur
          :history hist
          :bookmarks bms
          :picks picks
          :own own-prefix})
        {:cur-key (some-> (:url cur) rank/pick-key)
         :has-picks (boolean (seq picks))
         :has-own (boolean (some #(str/starts-with? (:url %) own-prefix) hist))
         :cur-nil? (nil? cur)}))))

(def gen-query
  (gen/one-of [(gen/fmap str/join (gen/vector (gen/elements (seq "acdeghiklmnorstuvw .:/")) 0 8))
               (gen/elements (concat ["" "g clojure" "g " "news.example/a"] words))]))

(def gen-mode (gen/elements ["omni" "edit" "tabs" "bookmarks"]))

(def gen-event
  "Events as the page sends them; candidates arrive with latest or stale gen offsets,
  and :select includes both valid ints and invalid non-int values."
  (gen/frequency
   [[8 (gen/fmap (fn [q] [:input q]) gen-query)]
    [6 (gen/return [:show])]
    [3 (gen/fmap (fn [[off i]] [:cands off i]) (gen/tuple (gen/elements [0 0 -1 -2 1]) (gen/choose 0 1)))]
    [1 (gen/return [:reload])]
    [4 (gen/fmap (fn [d] [:move d]) (gen/elements [1 -1 3 -7]))]
    [2 (gen/fmap (fn [i] [:select i]) (gen/one-of [(gen/choose -2 25) (gen/elements [nil 1.5 "0"])]))]
    [2 (gen/return [:pick])]
    [1 (gen/return [:escape])]
    [1 (gen/return [:reset])]]))

(defn rows-fn [mode] (fn [c q] (v/rows c mode q now opts)))

(defn- resolve-event
  "EVENT with :cands naming a read (using gen offset) and the candidates themselves."
  [state cand-sets [k a b :as e]]
  (if (= :cands k)
    [:cands (+ (:gen state) a) (nth cand-sets b)]
    e))

(defn run
  "Every [event view-before view-after] of EVENTS from the initial view."
  [mode cand-sets events]
  (let [rows (rows-fn mode)]
    (loop [s v/initial [e & more] events out []]
      (if-not e
        out
        (let [e (resolve-event s cand-sets e)
              s' (v/step s e rows)]
          (recur s' more (conj out [e s s'])))))))

(def gen-run (gen/tuple gen-mode (gen/vector gen-cands 2) (gen/vector gen-event 0 40)))

(def ^:private seen [:items :selected :for :query])

(defn- canon-url [url]
  (-> (rank/pick-key url) (str/replace #"#.*$" "") (str/replace #"/$" "")))

(defspec selection-stays-in-range 200
  (prop/for-all [[mode cs evs] gen-run]
    (every? (fn [[[k a] s {:keys [items selected]}]]
              (and (int? selected)
                   (if (empty? items) (zero? selected) (< -1 selected (count items)))
                   (or (not= k :select) (:ended s)
                       (if (and (int? a) (< -1 a (count (:items s))))
                         (= a selected)
                         (= (:selected s) selected)))))
            (run mode cs evs))))

(defspec nothing-changes-after-a-pick-or-escape 200
  (prop/for-all [[mode cs evs] gen-run]
    (every? (fn [[[k] s s']]
              (or (not (:ended s)) (= k :reset) (= (mapv s seen) (mapv s' seen))))
            (run mode cs evs))))

(defspec rows-are-always-for-their-text 200
  (prop/for-all [[mode cs evs] gen-run]
    (let [rows (rows-fn mode)]
      (every? (fn [[[k] s {:keys [items for query ended stale] :as s'}]]
                (and (or (nil? for) (some #(= items (rows % for)) cs))
                     (or (not= k :pick) (:ended s) (nil? (:cands s'))
                         (and (= ended :picked) (= for query) (not stale)
                              (= items (rows (:cands s') query))))))
              (run mode cs evs)))))

(defspec old-reads-never-replace-newer-ones 200
  (prop/for-all [[mode cs evs] gen-run]
    (every? (fn [[[k g] s s']]
              (or (= (:cands s) (:cands s')) (and (= k :cands) (= g (:gen s)))))
            (run mode cs evs))))

(defspec enter-opens-the-highlighted-row-when-fresh 200
  (prop/for-all [[mode cs evs] gen-run]
    (every? (fn [[[k] s s']]
              (or (not= k :pick) (:ended s) (:stale s) (not= (:query s) (:for s))
                  (and (= :picked (:ended s')) (= (v/picked s) (v/picked s')))))
            (run mode cs evs))))

(defspec reset-always-clears-selection-and-query 200
  (prop/for-all [[mode cs evs] gen-run]
    (every? (fn [[[k] _ s']]
              (or (not= k :reset)
                  (and (nil? (:ended s')) (= "" (:query s')) (zero? (:selected s')))))
            (run mode cs evs))))

(defspec escape-closes-without-a-pick 200
  (prop/for-all [[mode cs evs] gen-run]
    (every? (fn [[[k] s s']]
              (or (not= k :escape) (:ended s) (and (= :closed (:ended s')) (= (dissoc s :ended) (dissoc s' :ended)))))
            (run mode cs evs))))

(defspec a-frame-catches-up-with-the-typing 200
  (prop/for-all [[mode cs evs] gen-run]
    (let [{:keys [cands query ended] :as s} (v/step (last (last (cons [nil nil v/initial] (run mode cs evs)))) [:show] (rows-fn mode))]
      (or ended (nil? cands)
          (and (= query (:for s)) (not (:stale s)) (= (:items s) ((rows-fn mode) cands query)))))))

(defspec ranking-is-deterministic-bounded-deduped-sorted-and-filtered 200
  (prop/for-all [mode gen-mode c gen-cands q gen-query]
    (let [rows ((rows-fn mode) c q)
          typed (v/typed-item q (:engines opts) (:search-url opts))
          {:keys [cur-key]} (meta c)
          non-typed (remove #(= % typed) rows)
          scores (keep :score non-typed)
          omni? (#{"omni" "edit"} mode)]
      (and (= rows ((rows-fn mode) c q) (v/rows c mode q now opts))
           (<= (count rows) (if (#{"tabs" "bookmarks"} mode) 20 v/max-rows))
           (or (str/blank? q)
               (and (every? #(or (= % typed) (number? (:relevance %))) rows)
                    (apply >= (concat scores [##-Inf]))))
           (or (not omni?)
               (and (every? #(not (str/starts-with? (or (:url %) "") own-prefix))
                            (filter #(= "history" (:type %)) non-typed))
                    (or (nil? cur-key) (every? #(not= cur-key (rank/item-key %)) non-typed))
                    (let [ks (map (comp canon-url :url) non-typed)]
                      (= (count ks) (count (distinct ks))))))))))

(deftest generator-reaches-picks-own-nil-cur-stale-pick-and-bad-select
  (let [samples (gen/sample gen-cands 40)
        runs (gen/sample gen-run 60)]
    (is (some #(:has-picks (meta %)) samples) "reach: non-empty :picks")
    (is (some #(:has-own (meta %)) samples) "reach: own-prefixed URLs in history")
    (is (some #(:cur-nil? (meta %)) samples) "reach: nil :cur")
    (is (some (fn [[mode cs evs]]
                (some (fn [[[k] s _]] (and (= k :pick) (:stale s) (not (:ended s))))
                      (run mode cs evs)))
              runs)
        "reach: :pick while :stale")
    (is (some (fn [[_ _ evs]] (some (fn [[k a]] (and (= k :select) (not (int? a)))) evs)) runs)
        "reach: non-int :select")))

(deftest a-pick-freezes-the-rows
  (let [c (v/candidates {:history [{:type "history" :title "Notes" :url "https://notes.example/" :time now :visits 3}
                                   {:type "history" :title "Mail" :url "https://mail.example/" :time now :visits 3}]})
        go #(reduce (fn [s e] (v/step s e (rows-fn "omni"))) %1 %2)
        picked (go v/initial [[:cands 0 c] [:input "notes"] [:show] [:pick]])
        later (go picked [[:input ""] [:show] [:cands 0 c] [:show] [:move 1]])]
    (is (= "https://notes.example/" (:url (v/picked picked))))
    (is (= ["notes" (:items picked) 0] [(:for later) (:items later) (:selected later)]))))
