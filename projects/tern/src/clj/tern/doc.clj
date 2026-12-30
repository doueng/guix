(ns tern.doc
  (:require [clojure.string :as str]
            [tern.varv.md :as md]))

(def flag-unseen 1)
(def flag-recommended 1)
(def flag-picked 2)
(def flag-folded 4)

(defn block
  [kind line {:keys [lines depth tone flags indent] :or {lines 1 depth 0 flags 0 indent 0}} & strs]
  (into [(name kind) line lines depth (if tone (name tone) "") flags indent] (map str) (take 4 strs)))

(def placeholder
  (String. (Character/toChars 0x10EEEE)))

(def ^:private markup-re
  #"\[\[([^\]]*)\](?:\[([^\]]*)\])?\]|(?<=^|[\s\-('\"{])(?:([~=`])((?=\S)(?:(?!\3).)+(?<=\S))\3(?=$|[\s\-.,;:!?')}\[\"])|\*(\S|\S.*?\S)\*(?=$|[\s\-.,;:!?')}\[\"])|((?:/|~/|https?://)[^\s/]+/\S*[^\s.,;:!?')}\"]))")

(defn- pieces
  [s style]
  (let [m (re-matcher markup-re s)]
    (loop [at 0 out []]
      (if (.find m)
        (let [out (conj out [(subs s at (.start m)) style])]
          (recur (.end m)
                 (cond (.group m 1) (conj out [(or (.group m 2) (str/replace (.group m 1) #"^file:" "")) "l"])
                       (.group m 4) (conj out [(.group m 4) "c"])
                       (.group m 5) (into out (pieces (.group m 5) "b"))
                       :else (conj out [(.group m 6) "l"]))))
        (filterv (comp seq first) (conj out [(subs s at) style]))))))

(defn- join-pieces
  [pieces]
  (loop [[[t style] & more] pieces at 0 runs []]
    (if (nil? t)
      [(str/join (map first pieces)) (str/join " " runs)]
      (let [n (alength (.getBytes ^String t "UTF-8"))]
        (recur more (+ at n) (if style (conj runs at n style) runs))))))

(defn styled
  [s]
  (join-pieces (pieces s nil)))

(defn- styled-table-row
  [s]
  (if (re-matches #"\|[-+|]+" s)
    (let [t (-> s (str/replace "-" "─") (str/replace "+" "┼") (str/replace "|" "│"))]
      (join-pieces [[t "f"]]))
    (join-pieces (rest (mapcat (fn [cell]
                                 (let [ps (pieces cell nil)
                                       pad (- (md/width cell) (md/width (str/join (map first ps))))]
                                   (concat [["│" "f"]] ps (when (pos? pad) [[(str/join (repeat pad " ")) nil]]))))
                               (str/split s #"\|" -1))))))

(defn- styled-keys
  [s]
  (join-pieces (mapcat (fn [i hint]
                         (let [[k words] (str/split hint #" " 2)]
                           (concat (when (pos? i) [["  ·  " nil]]) [[k "k"]] (when words [[(str " " words) nil]]))))
                       (range) (str/split (str/trim s) #" {2,}"))))

(defn- table-row? [s] (str/starts-with? s "|"))

(defn with-runs
  [b]
  (if-let [i ({"card" 8 "option" 8 "kv" 8 "progress" 9 "prose" 7 "legend" 7} (b 0))]
    (let [s (b i)
          [text runs] (cond (= "legend" (b 0)) (styled-keys s)
                            (and (= "prose" (b 0)) (table-row? s)) (styled-table-row s)
                            :else (styled s))]
      (if (seq runs) (assoc (into b (repeat (- 11 (count b)) "")) i text 10 runs) (assoc b i text)))
    b))

(defn row-block
  [line {:keys [id title right source status unseen]}]
  (block :row line {:tone status :flags (if unseen flag-unseen 0)}
         id (str/replace (str title) #"\s+" " ") right (or source "")))

(defn list-blocks
  [shown]
  (vec (map-indexed (fn [i x]
                      (cond (nil? x) (block :blank i {})
                            (map? x) (row-block i x)
                            (= :legend (first x)) (block :legend i {} (second x))
                            (= :section-head (first x)) (block :section i {} (second x) (or (nth x 2 nil) ""))
                            (= :calm (first x)) (block :prose i {:tone :quiet} (second x) "")
                            (= :archived (first x)) (let [[_ n open? label] x]
                                                      (block :section i {:flags (if open? 0 flag-folded)} (or label (str n " archived"))))))
                    shown)))

(defn thread-blocks
  [items vl src]
  (when-not (some #(str/includes? % placeholder) vl)
    (let [n-src (count src)]
      (loop [[it & more] items j 0 out (transient [])]
        (if (or (nil? it) (>= j n-src))
          (persistent! out)
          (let [start (:start it)
                end (:end it)
                j0 (loop [k j] (if (and (< k n-src) (< (src k) start)) (recur (inc k)) k))
                j1 (loop [k j0] (if (and (< k n-src) (< (src k) end)) (recur (inc k)) k))]
            (if (> j1 j0)
              (let [{:keys [kind depth tone indent recommended picked s]} it
                    folded (and (#{:heading :section :card} kind)
                                (str/ends-with? (vl j0) " …"))
                    flags (bit-or (if recommended flag-recommended 0)
                                  (if picked flag-picked 0)
                                  (if folded flag-folded 0))
                    opts {:lines (- j1 j0)
                          :depth (or depth 0)
                          :tone tone
                          :flags flags
                          :indent (or indent 0)}
                    b (with-runs (apply block kind j0 opts s))]
                (recur more j1 (conj! out b)))
              (recur more j0 out))))))))

(def ^:private bucket-tones
  {"WAITING" :on-you "STOPPED" :on-you "FOLLOWUPS" :on-you "NEEDS-DECISION" :on-you
   "ARCHIVED" :archived "SNOOZED" :snoozed "STUCK" :stuck})

(def ^:private status-tones
  {"on-you" :on-you "waiting" :on-you "working" :working "stuck" :stuck "failed" :stuck "done" :done
   "archived" :archived "quiet" :quiet "snoozed" :snoozed})

(defn- thread-heading
  [title]
  (let [[_ bucket rest] (re-matches #"([A-Z][A-Z-]*) (.*)" title)
        [bucket rest] (if bucket [bucket rest] [nil title])
        [_ src rest'] (re-matches #"\[([^\]\s]+)\] (.*)" rest)
        rest (or rest' rest)
        [head tail] (let [i (str/index-of rest "  ")] (if i [(subs rest 0 i) (str/trim (subs rest i))] [rest ""]))
        status (first (str/split tail #"[ ·]+"))]
    [(or (status-tones status) (bucket-tones bucket) (when bucket :quiet)) head tail src]))

(defn- card-heading
  [title]
  (when-let [[_ id text] (re-matches #"([af]\d+|\d+) (.*)" title)]
    (let [[_ text' kind note] (re-matches #"(.*?)\s+\[([a-z-]+)(?: · ([^\]]*))?\]" text)]
      [(cond kind (keyword kind) (str/starts-with? id "f") :followup (str/starts-with? id "a") :question :else :choice)
       (if note (str id " · " note) id) (or text' text)])))

(defn- section-heading
  [title tone]
  (if-let [[_ who] (re-matches #"Last message(?: from (.*))?" title)]
    [(if (= :done tone) "Outcome" "Last message") (or who "")]
    (let [[t note] (str/split title #" {2,}" 2)] [t (or note "")])))

(defn- lead [s] (count (re-find #"^ *" s)))

(defn- frame-end
  [lines i]
  (or (some #(when (str/starts-with? (str/triml (lines %)) "╰─") %) (range (inc i) (count lines)))
      (dec (count lines))))

(defn- whole-lines
  [lines origins]
  (reduce (fn [out [i s o]]
            (if (and (nil? o) (seq out))
              (update-in out [(dec (count out)) 2] inc)
              (conj out [(if (and o (str/ends-with? s " …") (not (str/ends-with? o " …"))) (str o " …") (or o s)) i 1])))
          [] (map vector (range) lines (or origins lines))))

(defn- item [s] (re-matches #"( *)([-+*]|\d{1,9}[.)]) (.*)" s))

(defn- line-blocks
  [lines]
  (let [n (count lines)]
    (loop [i 0 out [] cards [] level 0 ctx nil]
        (if (>= i n)
          out
          (let [s (lines i)
                depth (count cards)
                at (fn [kind & strs] (apply block kind i {:depth depth} strs))]
            (if-let [[_ stars title] (re-matches #"(\*+) (.*)" s)]
              (let [lv (count stars)
                    folded (str/ends-with? title " …")
                    title (if folded (subs title 0 (- (count title) 2)) title)
                    fl (if folded flag-folded 0)
                    cards (filterv #(< % lv) cards)]
                (if (= 1 lv)
                  (let [[tone head tail src] (thread-heading title)]
                    (recur (inc i) (conj out (block :heading i {:tone tone :flags fl} head tail (or src ""))) [] 1 :heading))
                  (if-let [[tone id text] (card-heading title)]
                    (let [cards (conj cards lv)]
                      (recur (inc i) (conj out (block :card i {:tone tone :flags fl :depth (count cards)} id text)) cards lv :card))
                    (let [thread (some #(when (= "heading" (% 0)) (% 4)) (rseq out))
                          [t note] (section-heading title (some-> thread not-empty keyword))]
                      (recur (inc i) (conj out (block :section i {:depth (count cards) :flags fl :indent (max 0 (- lv 2))} t note)) cards lv
                             (if (#{"Progress" "History"} t) :progress :section))))))
              (cond
                (str/blank? s) (recur (inc i) (conj out (at :blank)) cards level ctx)

                (str/starts-with? (str/triml s) "╭─ ")
                (let [e (frame-end lines i)
                      ind (+ (lead s) 2)
                      body (mapv #(let [l (lines %)] (if (>= (lead l) ind) (subs l ind) (str/triml l))) (range (inc i) e))
                      closed (str/starts-with? (str/triml (lines e)) "╰─")
                      body (if closed body (conj body (str/triml (lines e))))]
                  (recur (inc e) (conj out (block :code i {:lines (inc (- e i)) :depth depth}
                                                  (subs (str/triml s) 3) (str/join "\n" body)))
                         cards level ctx))

                :else
                (let [t (str/trim s)
                      prev (peek out)
                      wrapped (and prev (= "prose" (prev 0)) (pos? (count (prev 8)))
                                   (= (lead s) (+ (inc level) (prev 6) (count (prev 8)))))
                      [kind & strs]
                      (or (when (= ctx :card)
                            (when-let [[_ num text] (re-matches #"(\d+)\. (.*)" t)]
                              (let [rec (re-find #"\s+\(recommended\)" text)
                                    pick (re-find #"\s+<- picked" text)
                                    text (-> text (str/replace #"\s+\(recommended\)" "") (str/replace #"\s+<- picked" ""))]
                                [:option (bit-or (if rec flag-recommended 0) (if pick flag-picked 0)) (str num ".") text])))
                          (when (= ctx :progress)
                            (when-let [[_ time kind text] (re-matches #"(\S+(?: \d\d:\d\d)?)  (\S+) +(.*)" t)]
                              [:progress 0 time kind text]))
                          (when (and (#{:card :heading} ctx) (not wrapped))
                            (when-let [[_ k v] (re-matches #"([A-Za-z][A-Za-z -]{0,15}): +(.+)" t)]
                              (if (= "Keys" k) [:legend 0 v] [:kv 0 k v])))
                          (if-let [[_ sp mark text] (item s)]
                            [:prose 0 text (str mark " ") (count sp)]
                            [:prose 0 t "" (lead s)]))
                      [flags & strs] strs]
                  (if (= :prose kind)
                    (let [[text bullet ind] strs
                          base (inc level)
                          ind (max 0 (- ind base))
                          joins (and prev (= "prose" (prev 0)) (= (prev 3) depth) (= "" bullet)
                                     (= ind (+ (prev 6) (count (prev 8))))
                                     (not (or (table-row? text) (table-row? (prev 7)))))]
                      (if joins
                        (recur (inc i) (conj (pop out) (-> prev (update 2 inc) (update 7 #(str % " " text)))) cards level ctx)
                        (recur (inc i) (conj out (block :prose i {:depth depth :indent ind} text bullet)) cards level ctx)))
                    (recur (inc i) (conj out (apply block kind i {:depth depth :flags flags
                                                                    :tone (when (= "Needs you" (first strs))
                                                                            (if (= "nothing" (second strs)) :quiet :on-you))} strs))
                             cards level ctx))))))))))

(defn org-blocks
  [lines & [origins]]
  (when-not (some #(str/includes? % placeholder) lines)
    (let [whole (whole-lines lines origins)]
      (mapv (fn [[_ line n :as b]]
              (let [[_ from] (whole line)
                    [_ to k] (whole (+ line n -1))]
                (with-runs (assoc b 1 from 2 (- (+ to k) from)))))
            (line-blocks (mapv first whole))))))
