(ns tern.varv.view
  (:require [clojure.string :as str]
            [tern.varv.md :as md]))

(defn heading
  [line]
  (when-let [[_ stars title] (re-matches #"(\*+) (.*)" line)]
    [(count stars) title]))

(defn heading-name
  [level title]
  (let [words (str/split title #" ")]
    (cond (and (= 1 level) (re-matches #"[A-Z-]+" (first words)) (second words)) (second words)
          (re-matches #"[af]\d+" (first words)) (first words)
          (str/starts-with? title "Last message") "Last message"
          (= 2 level) (first (str/split title #" {2,}"))
          :else title)))

(defn- outline*
  [lines]
  (let [lines (vec lines)
        hs (loop [i 0 stack [] out []]
             (if (= i (count lines))
               out
               (if-let [[level title] (heading (lines i))]
                 (let [stack (conj (vec (take-while #(< (:level %) level) stack))
                                   {:level level :name (heading-name level title)})]
                   (recur (inc i) stack (conj out {:line i :level level :key (str/join "/" (map :name stack))})))
                 (recur (inc i) stack out))))]
    (vec (for [[k h] (map-indexed vector hs)]
           (assoc h :end (or (some #(when (<= (:level %) (:level h)) (:line %)) (subvec hs (inc k)))
                             (count lines)))))))

(def ^:private outlines
  (atom []))

(defn outline
  [lines]
  (let [o (or (some (fn [[ls o]] (when (identical? ls lines) o)) @outlines) (outline* lines))]
    (swap! outlines (fn [os] (into [[lines o]] (take 7) (remove #(identical? lines (first %)) os))))
    o))

(defn fold-view
  [lines folded]
  (let [lines (vec lines)
        by-line (into {} (map (juxt :line identity)) (outline lines))]
    (loop [i 0 out [] src []]
      (if (>= i (count lines))
        {:lines out :src src}
        (let [h (by-line i)]
          (if (and h (contains? folded (:key h)) (> (:end h) (inc i)))
            (recur (:end h) (conj out (str (lines i) " …")) (conj src i))
            (recur (inc i) (conj out (lines i)) (conj src i))))))))

(defn default-folds
  [lines split?]
  (set (for [{:keys [key level line]} (outline lines)
             :let [title (second (heading (nth lines line)))]
             :when (cond (str/ends-with? key "/Details") true
                         (re-matches #"[^/]+/(?:History|Worker)" key) true
                         (str/ends-with? key "/Last message") (not split?)
                         (= 1 level) (and (not split?)
                                          (or (str/starts-with? title "ARCHIVED ")
                                              (not-any? #(and (re-find #"/[af]\d+$" (:key %)) (str/starts-with? (:key %) (str key "/")) (= 2 (:level %)))
                                                        (outline lines))))
                         :else false)]
         key)))

(defn key-at
  [lines i]
  (:key (last (filter #(<= (:line %) i) (outline lines)))))

(defn thread-at [lines i] (some-> (key-at lines i) (str/split #"/") first))

(defn ask-at
  [lines i]
  (some->> (some-> (key-at lines i) (str/split #"/")) second (re-matches #"a\d+")))

(defn followup-at
  [lines i]
  (some->> (some-> (key-at lines i) (str/split #"/")) second (re-matches #"f\d+")))

(defn option-at
  [line]
  (some-> (re-matches #"\s+(\d+)\. .*" (str line)) second parse-long))

(defn subtree
  [lines id]
  (when-let [h (some #(when (= id (:key %)) %) (outline lines))]
    (subvec (vec lines) (:line h) (:end h))))

(defn- one-line [s] (str/trim (str/replace (str s) #"\s+" " ")))

(defn needs
  [{:keys [asks followups status line]} section]
  (let [n (fn [k word] (when (pos? k) (str k " " word (when (not= 1 k) "s"))))
        by (frequencies (map #(if (#{:review :action} (:kind %)) (:kind %) :question) asks))
        open (remove nil? [(n (by :question 0) "question") (n (by :review 0) "review") (n (by :action 0) "action")
                           (n (count followups) "follow-up")])
        paused? (str/starts-with? (str line) "paused ")]
    (cond (seq open) (str (str/join ", " open) (when (= :stopped (keyword section)) "; its Worker waits for the answer"))
          paused? "Worker paused (u resumes)"
          (= :needs-attention (keyword section)) (if (= :stuck (keyword status)) "a look: its Worker is stuck" "a look")
          :else "nothing")))

(defn summary-rows
  [line said?]
  (let [line (one-line line)]
    (if-let [[_ landed reason note] (re-matches #"W\d+ (?:done|failed|cancelled)(?:, landed (\w+))?(?:: (.*?))?(?:\. Last note: (.*))?" line)]
      (cond-> []
        landed (conj ["Landed" landed])
        reason (conj ["Reason" reason])
        (and note (not said?)) (conj ["Last note" note]))
      (if (= "" line) [] [["Latest" line]]))))

(defn- card-page
  [[head & body]]
  (let [followup? (re-find #"^\*\* f\d" head)
        by (when followup? (some #(second (re-find #"^   Why: .*  \(from (\S+)\)" %)) body))
        head (if by (str/replace head #"\]$" (str " · " by "]")) head)
        review? (str/includes? head "  [review]")
        body (map #(str/replace % #"(?:  \(from \S+\))?  (?:a accept  d defer  x dismiss|A approve)$" "") body)
        [top subs] (split-with #(not (str/starts-with? % "*** ")) body)
        options (count (filter #(re-find #"^   \d+\. " %) top))
        answer (drop-while #(not= "*** Answer" %) subs)
        subs (if (every? str/blank? (rest answer)) (take (- (count subs) (count answer)) subs) subs)
        hints (cond followup? ["a accept" "d defer" "x dismiss"]
                    review? ["A approve" "i answer" "s send"]
                    :else (concat (when (pos? options) [(if (= 1 options) "1 pick" (str "1-" options " pick"))])
                                  (when (some #(re-find #"  \(recommended\)" %) top) [". recommended"])
                                  ["i answer" "s send"]))]
    (concat [head] (remove str/blank? top) [(str "   Keys: " (str/join "  " hints))] subs)))

(defn thread-page
  [subtree {:keys [row section progress latest]}]
  (let [[[heading & body] & parts] (reduce (fn [out l] (if (str/starts-with? l "** ") (conj out [l]) (conj (pop out) (conj (peek out) l))))
                                           [[]] subtree)
        note (remove str/blank? (str/split-lines (str (get-in row [:draft :note]))))
        message? #(str/starts-with? (first %) "** Last message")
        {:keys [line asks followups worker history]} row
        waits? (or (seq asks) (seq followups))
        said? (boolean (some message? parts))
        trim-end (fn [ls] (reverse (drop-while str/blank? (reverse ls))))
        earlier (remove #{latest} history)]
    (concat
     [heading]
     (if (nil? row)
       body
       (concat [(str "  Needs you: " (needs row section))]
               (for [[k v] (summary-rows (when-not (seq asks) line) said?)
                     :when (not (and waits? (= "Latest" k)))]
                 (str "  " k ": " v))
               (when (seq note) (cons (str "  Your note: " (first note)) (map #(str "             " (str/trim %)) (rest note))))
               (when-not (seq asks)
                 [(str "  Keys: " (str/join "  " (concat (when latest ["RET transcript"]) ["n note"]
                                                         (when (= :needs-attention (keyword section)) ["u resume"])
                                                         (if worker ["x cancel"] ["a archive"]) ["g? all keys"])))])))
     (mapcat #(cons "" (trim-end %)) (filter message? parts))
     (mapcat #(cons "" (trim-end (card-page %))) (remove message? parts))
     ["" (str "** History" (cond (nil? progress) "  loading"
                               (seq progress) (str "  " (count progress) (if (= 1 (count progress)) " event" " events"))))]
     (cond (nil? progress) ["   …"] (empty? progress) ["   nothing yet"] :else progress)
     ["" (str "** Worker" (when latest (str "  " latest)))
      (str "   " (if latest (str latest "'s transcript") "its Worker's transcript"))]
     (when (seq earlier) [(str "   Before it: " (str/join ", " earlier))]))))

(def progress-hang
  26)

(def narrow-progress-hang
  16)

(def wide-cols
  64)

(def head-hang
  8)

(defn- cut-token
  [tok n]
  (if (or (<= (md/width tok) n) (str/includes? tok " "))
    [tok]
    (loop [i 0 out [] cur "" w 0]
      (if (>= i (count tok))
        (conj out cur)
        (let [k (Character/charCount (.codePointAt ^String tok (int i)))
              ch (subs tok i (+ i k))
              cw (md/width ch)]
          (if (and (pos? w) (> (+ w cw) n))
            (recur i (conj out cur) "" 0)
            (recur (+ i k) out (str cur ch) (+ w cw))))))))

(defn hang-wrap
  [pre body tag hang cols]
  (let [first-w (max 1 (- cols (md/width pre) (md/width tag)))
        rest-w (max 1 (- cols hang))
        toks (mapcat #(cut-token % rest-w) (md/tokens body))
        rows (loop [[t & more :as ts] toks budget first-w cur nil out []]
               (cond (nil? t) (conj out (or cur ""))
                     (nil? cur) (if (or (<= (md/width t) budget) (= budget rest-w))
                                  (recur more budget t out)
                                  (recur ts rest-w nil (conj out "")))
                     (<= (+ (md/width cur) 1 (md/width t)) budget) (recur more budget (str cur " " t) out)
                     :else (recur ts rest-w nil (conj out cur))))
        pad (apply str (repeat hang \space))]
    (into [(str/trimr (str pre (first rows) tag))] (map #(str pad %)) (rest rows))))

(defn- hang-parts
  [line cols]
  (let [tagged (fn [s] (if-let [[_ b t] (re-matches #"(.*?\S)(  \S.*)" s)] [b t] [s ""]))]
    (cond
      (str/blank? line) nil
      (re-find #"^\s*[|╭╰│]" line) nil
      :else
      (if-let [[_ stars text] (re-matches #"(\*+ )(.*)" line)]
        (let [[b t] (tagged text)] [stars b t head-hang])
        (if-let [[_ pre text] (re-matches #"(   \d\d-\d\d \d\d:\d\d  \S+ +)(.*)" line)]
          [pre text "" (if (< cols wide-cols) narrow-progress-hang (max progress-hang (md/width pre)))]
          (if-let [[_ pre text] (re-matches #"( +\d+\. )(.*)" line)]
            (let [[b t] (tagged text)] [pre b t (count pre)])
            (let [[_ pre text] (re-matches #"( *(?:[-+] )?)(.*)" line)]
              [pre text "" (count pre)])))))))

(defn- card-heading? [l] (boolean (re-matches #"\*\* [af]\d+ .*" l)))

(defn wrap-thread
  [lines cols]
  (loop [[l & more :as ls] (seq lines) framed false text-above false out (transient []) from (transient [])]
    (if (empty? ls)
      (with-meta (persistent! out) {:origins (persistent! from)})
      (let [opens (str/starts-with? l md/frame-open)
            closes (str/starts-with? l md/frame-close)
            parts (when-not (or framed opens closes (<= (md/width l) cols)) (hang-parts l cols))
            spaced (and text-above (not framed) (card-heading? l))
            out (if spaced (conj! out "") out)
            from (if spaced (conj! from "") from)
            rows (if parts (apply hang-wrap (conj parts cols)) [l])]
        (recur more (and (not closes) (or opens framed)) (not (str/blank? l))
               (reduce conj! out rows)
               (reduce conj! (conj! from l) (repeat (dec (count rows)) nil)))))))

(def ^:private thread-status-tones
  {:on-you :on-you :waiting :on-you :working :working :stuck :stuck :failed :stuck
   :done :done :archived :archived :quiet :quiet :snoozed :snoozed})

(def ^:private thread-section-tones
  {:waiting :on-you :stopped :on-you :followups :on-you :needs-decision :on-you
   :archived :archived :snoozed :snoozed :stuck :stuck})

(defn- wrap-item-line
  [l cols]
  (if (or (nil? cols) (<= (md/width l) cols))
    [l]
    (if-let [parts (hang-parts l cols)]
      (apply hang-wrap (conj parts cols))
      [l])))

(defn- md-doc-items
  [text level depth cols]
  (let [raw (md/convert-items text {:level level :cols cols})
        trimmed (loop [xs raw]
                  (if (and (seq xs) (= :blank (:kind (peek xs))))
                    (recur (pop xs))
                    xs))]
    (mapv (fn [{:keys [kind level lines] :as it}]
            (let [it (assoc it :depth depth)]
              (if (= :section kind)
                (assoc it
                       :indent (max 0 (- level 2))
                       :lines (vec (mapcat #(wrap-item-line % cols) lines)))
                it)))
          trimmed)))

(defn- progress-item
  [p cols]
  (if (map? p)
    (let [{:keys [time kind text]} p
          t (str time)
          k (str kind)
          txt (str text)
          l (format "   %s  %-9s %s" t k txt)]
      {:lines (wrap-item-line l cols) :kind :progress :depth 0 :s [t k txt]})
    (let [s (str p)]
      (if-let [[_ t k txt] (re-matches #"\s*(\S+(?: \d\d:\d\d)?)  (\S+) +(.*)" s)]
        {:lines (wrap-item-line s cols) :kind :progress :depth 0 :s [t k txt]}
        {:lines (wrap-item-line s cols) :kind :prose :depth 0 :indent 0 :s [(str/trim s) ""]}))))

(defn format-gates
  "Render real workflow gate results [{:name :status}] as 'check ✓ verify ✓ pre-review ?'.
  Renders automated 'review' gate as 'pre-review' so it never contradicts a
  pending human review ask. Returns nil when GATES is empty."
  [gates]
  (when (seq gates)
    (str/join " "
              (for [{:keys [name status]} gates
                    :let [label (if (= "review" name) "pre-review" name)]]
                (str label " " (case (some-> status keyword) :pass "✓" :fail "✗" "?"))))))

(defn- diff-stat-label [{:keys [summary files first-file]}]
  (when summary
    (str summary
         (cond (and (= 1 files) first-file) (str " (" first-file ")")
               files (str " (" files (if (= 1 files) " file)" " files)"))))))

(defn thread-doc-page
  [{:keys [section row progress latest age]} cols]
  (let [{:keys [id title came-back model execution asks followups line draft
                worker history final final-from final-preview status
                goal item-key goal-title gates unmet-after unmet-after-labels
                blocks blocks-labels]} row
        sec-kw (keyword (or section :quiet))
        paused? (str/starts-with? (str line) "paused ")
        failed? (= :failed (some-> execution keyword))
        has-review? (boolean (some #(= :review (some-> (:kind %) keyword)) asks))
        exec-kw (cond paused? :paused
                      has-review? :review
                      (not (contains? #{nil :none} execution)) (keyword execution)
                      :else nil)
        tail (str/join " · " (remove str/blank? [(when goal id) (when exec-kw (name exec-kw)) age]))
        goal-crumb (when goal (str goal (when item-key (str "·" item-key)) " "))
        head-title (str (or goal-crumb (str id " ")) title
                        (when came-back " (came back)")
                        (when model (str " [" model "]")))
        head-line (str "* " (str/upper-case (name sec-kw)) " " head-title
                       (when-not (str/blank? tail) (str "  " tail)))
        tone (cond paused? :stuck
                   failed? :stuck
                   has-review? :on-you
                   :else (or (thread-status-tones exec-kw)
                             (thread-section-tones sec-kw)
                             (when status (thread-status-tones (keyword status)))
                             :quiet))
        waits? (boolean (or (seq asks) (seq followups)))
        said? (boolean (and final-from (or final final-preview)))
        needs-text (cond failed? "Worker failed"
                         :else (needs row sec-kw))
        gates-text (format-gates gates)
        u-labels (or (not-empty unmet-after-labels) unmet-after)
        b-labels (or (not-empty blocks-labels) blocks)
        deps-text (when (or (seq u-labels) (seq b-labels))
                    (str/join " · "
                              (remove nil?
                                      [(when (seq u-labels) (str "waits on " (str/join ", " u-labels)))
                                       (when (seq b-labels) (str "blocks " (str/join ", " b-labels)))])))
        note (remove str/blank? (str/split-lines (str (get-in row [:draft :note]))))
        earlier (remove #{latest} history)
        blank0 {:lines [""] :kind :blank :depth 0}
        items (transient [])]
    (conj! items {:lines (wrap-item-line head-line cols)
                  :kind :heading :depth 0 :tone tone
                  :s [head-title tail ""]})
    (when goal-title
      (conj! items {:lines (wrap-item-line (str "  Goal: " goal " " goal-title) cols)
                    :kind :kv :depth 0 :s ["Goal" (str goal " " goal-title)]}))
    (conj! items {:lines (wrap-item-line (str "  Needs you: " needs-text) cols)
                  :kind :kv :depth 0 :tone (if (= "nothing" needs-text) :quiet :on-you)
                  :s ["Needs you" needs-text]})
    (when (and gates-text (not has-review?))
      (conj! items {:lines (wrap-item-line (str "  Gates: " gates-text) cols)
                    :kind :kv :depth 0 :s ["Gates" gates-text]}))
    (when deps-text
      (conj! items {:lines (wrap-item-line (str "  Links: " deps-text) cols)
                    :kind :kv :depth 0 :s ["Links" deps-text]}))
    (doseq [[k v] (summary-rows (when-not (seq asks) line) said?)
            :when (not (and waits? (= "Latest" k)))]
      (conj! items {:lines (wrap-item-line (str "  " k ": " v) cols)
                    :kind :kv :depth 0 :s [k v]}))
    (when (seq note)
      (let [note-lines (vec (mapcat #(wrap-item-line % cols)
                                    (cons (str "  Your note: " (first note))
                                          (map #(str "             " (str/trim %)) (rest note)))))]
        (conj! items {:lines note-lines :kind :kv :depth 0
                      :s ["Your note" (str/join " " (map str/trim note))]})))
    (when-not (seq asks)
      (let [resumable? (or paused? (and (= :needs-attention sec-kw) (not failed?)))
            hints (str/join "  " (concat (when latest ["RET transcript"]) ["n note"]
                                         (when goal ["g o goal"])
                                         (when resumable? ["u resume"])
                                         (if worker ["x cancel"] ["a archive"]) ["g? keys"]))]
        (conj! items {:lines (wrap-item-line (str "  Keys: " hints) cols)
                      :kind :legend :depth 0 :s [hints]})))
    (when said?
      (conj! items blank0)
      (conj! items {:lines (wrap-item-line (str "** Last message from " final-from) cols)
                    :kind :section :depth 0 :indent 0
                    :s [(if (= :done tone) "Outcome" "Last message") (str final-from)]})
      (if (= :loading final)
        (conj! items {:lines ["   …"] :kind :prose :depth 0 :indent 0 :s ["…" ""]})
        (doseq [it (md-doc-items (or final final-preview) 2 0 cols)]
          (conj! items it))))
    (doseq [{aid :id :keys [text options recommended kind revision evidence-sha diff-stat details evidence reversibility]} asks
            :let [ask-kind (or (some-> kind keyword) :question)
                  picked (get-in draft [:picks aid])
                  answer (get-in draft [:answers aid])
                  review? (= :review ask-kind)
                  rev-tag (when reversibility (str " · " (name reversibility)))
                  head-l (str "** " aid " " text
                              (when (or (not= :question ask-kind) rev-tag)
                                (str "  [" (name ask-kind) rev-tag "]")))]]
      (conj! items blank0)
      (conj! items {:lines (wrap-item-line head-l cols)
                    :kind :card :depth 1 :tone ask-kind
                    :s [(str aid) (str text)]})
      (when review?
        (let [ds-str (diff-stat-label diff-stat)
              rev-text (str/join "  ·  "
                                 (remove nil?
                                         [(str "rev " revision)
                                          ds-str
                                          (when (not (str/blank? (str evidence-sha)))
                                            (str "evidence " (subs (str evidence-sha "        ") 0 8)))
                                          (or gates-text "gates: not run")]))]
          (conj! items {:lines (wrap-item-line (str "   " rev-text) cols)
                        :kind :prose :depth 1 :indent 0 :s [rev-text ""]})))
      (doseq [[i {oid :id label :label}] (map-indexed vector options)
              :let [rec? (and (some? recommended) (= oid recommended))
                    pick? (and (some? picked) (= oid picked))
                    num (str (inc i) ".")
                    opt-l (str "   " num " " label
                               (when rec? "  ★ (recommended)")
                               (when pick? "  <- picked"))]]
        (conj! items {:lines (wrap-item-line opt-l cols)
                      :kind :option :depth 1 :recommended rec? :picked pick?
                      :s [num (str label)]}))
      (let [hints (str/join "  " (if review?
                                   ["A approve" "i request changes" "s send"]
                                   (concat (when (seq options)
                                             [(if (= 1 (count options)) "1 pick" (str "1-" (count options) " pick"))])
                                           (when (some #(and (some? recommended) (= (:id %) recommended)) options)
                                             [". recommended"])
                                           ["i answer" "s send"])))]
        (conj! items {:lines (wrap-item-line (str "   Keys: " hints) cols)
                      :kind :legend :depth 1 :s [hints]}))
      (when (or details evidence)
        (conj! items {:lines ["*** Details"] :kind :section :depth 1 :indent 1 :s ["Details" ""]})
        (when details
          (doseq [it (md-doc-items details 3 1 cols)]
            (conj! items it)))
        (when evidence
          (let [ev (if (str/starts-with? evidence "/") (str "[[file:" evidence "][" evidence "]]") evidence)]
            (conj! items {:lines (wrap-item-line (str "    " ev) cols)
                          :kind :prose :depth 1 :indent 0 :s [ev ""]}))))
      (when-not (str/blank? answer)
        (conj! items {:lines ["*** Answer"] :kind :section :depth 1 :indent 1 :s ["Answer" ""]})
        (doseq [al (str/split-lines (str answer))]
          (conj! items {:lines (wrap-item-line (str "    " al) cols)
                        :kind :prose :depth 1 :indent 0 :s [(str/trim al) ""]}))))
    (doseq [{fid :id ftitle :title :keys [severity why brief evidence due by imported]} followups
            :let [sev (if severity (name severity) "normal")
                  note-parts (remove nil? [sev (when due "due again") (when imported "imported") by])
                  note-str (str/join " · " note-parts)
                  card-id (str fid " · " note-str)
                  head-l (str "** " fid " " ftitle "  [follow-up · " note-str "]")
                  why-line (first (str/split-lines (str why)))]]
      (conj! items blank0)
      (conj! items {:lines (wrap-item-line head-l cols)
                    :kind :card :depth 1 :tone :followup
                    :s [card-id (str ftitle)]})
      (conj! items {:lines (wrap-item-line (str "   Why: " why-line) cols)
                    :kind :kv :depth 1 :s ["Why" why-line]})
      (conj! items {:lines (wrap-item-line "   Keys: a accept  d defer  x dismiss" cols)
                    :kind :legend :depth 1 :s ["a accept  d defer  x dismiss"]})
      (conj! items {:lines ["*** Details"] :kind :section :depth 1 :indent 1 :s ["Details" ""]})
      (when-not (str/blank? brief)
        (doseq [it (md-doc-items brief 3 1 cols)]
          (conj! items it)))
      (when evidence
        (let [ev (if (str/starts-with? evidence "/") (str "[[file:" evidence "][" evidence "]]") evidence)]
          (conj! items {:lines (wrap-item-line (str "    " ev) cols)
                        :kind :prose :depth 1 :indent 0 :s [ev ""]}))))
    (conj! items blank0)
    (let [hnote (cond (nil? progress) "loading"
                      (seq progress) (str (count progress) (if (= 1 (count progress)) " event" " events"))
                      :else "")]
      (conj! items {:lines (wrap-item-line (str "** History" (when (seq hnote) (str "  " hnote))) cols)
                    :kind :section :depth 0 :indent 0 :s ["History" hnote]}))
    (cond
      (nil? progress) (conj! items {:lines ["   …"] :kind :prose :depth 0 :indent 0 :s ["…" ""]})
      (empty? progress) (conj! items {:lines ["   nothing yet"] :kind :prose :depth 0 :indent 0 :s ["nothing yet" ""]})
      :else (doseq [p progress] (conj! items (progress-item p cols))))
    (conj! items blank0)
    (conj! items {:lines (wrap-item-line (str "** Worker" (when latest (str "  " latest))) cols)
                  :kind :section :depth 0 :indent 0 :s ["Worker" (or latest "")]})
    (let [wt (if latest (str latest "'s transcript") "its Worker's transcript")]
      (conj! items {:lines (wrap-item-line (str "   " wt) cols)
                    :kind :prose :depth 0 :indent 0 :s [wt ""]}))
    (when (seq earlier)
      (let [et (str "Before it: " (str/join ", " earlier))]
        (conj! items {:lines (wrap-item-line (str "   " et) cols)
                      :kind :prose :depth 0 :indent 0 :s [et ""]})))
    (loop [[it & more] (persistent! items) i 0 ls (transient []) out (transient [])]
      (if (nil? it)
        {:lines (persistent! ls) :items (persistent! out)}
        (let [n (count (:lines it))]
          (recur more (+ i n)
                 (reduce conj! ls (:lines it))
                 (conj! out (assoc (dissoc it :lines) :start i :end (+ i n)))))))))

(defn split-header [text]
  (let [[header & more] (str/split-lines (str text))] [header (vec more)]))

(def glyphs
  {:on-you "●" :stuck "✖" :working "◐" :done "✓" :archived "▪" :quiet "·"})

(defn row-right
  [{:keys [asks followups age]}]
  (let [n (count asks)
        f (count followups)]
    (str/trim (str (if (pos? n) (str n "?") "") (if (pos? f) (str " " f "f") "") " " age))))

(defn row-doc
  [{:keys [id title status unseen] :as row}]
  {:id (str id) :title title :right (row-right row) :status status :unseen unseen})

(defn row-line
  [{:keys [id title status unseen] :as row} width]
  (let [right (row-right row)
        tw (max 8 (- width 9 (max 6 (count right))))
        title (let [t (str/replace (str title) #"\s+" " ")] (if (> (count t) tw) (str (subs t 0 (dec tw)) "…") t))]
    (str (if unseen "•" " ") (get glyphs status "·") " " (format "%-4s" id) " "
         (format (str "%-" tw "s") title) " " (format (str "%" (max 6 (count right)) "s") right))))

(def needs-you-sections
  #{:stopped :waiting :followups})

(defn group
  [section]
  (let [s (keyword section)]
    (cond (needs-you-sections s) :you (= :quiet s) :fyi :else :progress)))

(defn list-lines
  [rows width show-archived]
  (let [archived (filter #(= :archived (:section %)) rows)
        live (remove #(= :archived (:section %)) rows)
        groups (partition-by (comp group :section) live)
        row (fn [r] [(row-line r width) (:id r) (row-doc r)])
        legend "● you  ◐ working  ✖ stuck  ✓ done  · quiet  • new"
        shown (concat (apply concat (interpose [["" nil nil]] (for [g groups] (map row g))))
                      (when (seq archived)
                        (cons [(str "  " (if show-archived "▾" "▸") " " (count archived) " archived") :archived [:archived (count archived) show-archived]]
                              (when show-archived (map row archived))))
                      [["" nil nil] [legend nil [:legend legend]]])]
    {:lines (mapv first shown) :ids (mapv second shown) :doc (mapv #(nth % 2) shown)}))

(defn choose
  [selected before now waiting?]
  (let [shown (set now)
        at (when selected (first (keep-indexed #(when (= %2 selected) %1) before)))]
    (cond (shown selected) selected
          (and at (seq now)) (or (some shown (drop (inc at) before)) (last now))
          :else (or (first (filter waiting? now)) (first now)))))

(defn- content-text [c]
  (cond (string? c) c
        (sequential? c) (str/join "\n" (keep #(case (:type %) "text" (:text %) ("image" "image_url") "[image]" nil) c))
        :else (str c)))

(defn indent [prefix s]
  (str/join "\n" (map #(if (str/blank? %) "" (str prefix %)) (str/split-lines (str s)))))

(def result-lines
  4)

(def frame-open
  md/frame-open)

(def frame-close md/frame-close)

(defn frame
  [label body]
  (concat [(str frame-open label)] (map #(if (str/blank? %) "" (str "  " %)) body) [frame-close]))

(defn message-lines
  ([m open] (message-lines m open nil))
  ([m open cols]
   (case (:role m)
     "user" (let [[first-line & more] (str/split-lines (str/trim (content-text (:content m))))]
              (into [(str "* " (or first-line ""))] (when (seq more) (str/split-lines (indent "  " (str/join "\n" more))))))
     "assistant" (into (let [t (str/trim (content-text (:content m)))] (if (str/blank? t) [] (md/convert t {:level 1 :cols cols})))
                       (mapcat (fn [{:keys [function]}]
                                 (let [args (:arguments function)
                                       code (or (when (string? args)
                                                  (try (:code ((requiring-resolve 'cheshire.core/parse-string) args true))
                                                       (catch Exception _ nil)))
                                                (:code args)
                                                args)]
                                   (frame "clojure" (str/split-lines (str code)))))
                               (:tool_calls m)))
     "tool" (let [ls (str/split-lines (str (content-text (:content m))))
                  id (:tool_call_id m)
                  cut (and (not (contains? open id)) (> (count ls) result-lines))]
              (frame "result" (concat (if cut (take result-lines ls) ls)
                                      (when cut [(str "… " (- (count ls) result-lines) " more lines, TAB shows them")]))))
     [])))

(def ^:private result-open (str frame-open "result"))

(defn result-at
  [lines i]
  (let [lines (vec lines)]
    (loop [j (min i (dec (count lines)))]
      (when (>= j 0)
        (let [l (lines j)]
          (cond (= l result-open) (count (filter #(= result-open %) (subvec lines 0 j)))
                (and (= l frame-close) (< j i)) nil
                (str/starts-with? l frame-open) nil
                :else (recur (dec j))))))))

(defn result-id
  [msgs k]
  (when k (nth (keep #(when (= "tool" (:role %)) (:tool_call_id %)) msgs) k nil)))

(defn split-complete
  [s]
  (let [i (str/last-index-of s "\n")]
    (if (nil? i) [[] s] [(vec (remove str/blank? (str/split (subs s 0 i) #"\n"))) (subs s (inc i))])))

(def placeholder (String. (Character/toChars 0x10EEEE)))

(defn image-id
  [key]
  (let [h (reduce (fn [h c] (bit-and (* (bit-xor h (long c)) 16777619) 0xffffffff)) 2166136261 (str key))]
    (inc (mod h 0xfffffe))))

(defn image-size
  [[pw ph] width ratio]
  (let [cols (max 1 (min width 128))
        rows (Math/round (double (* cols (/ (double ph) (max 1 pw)) ratio)))]
    [cols (max 1 (min rows 128))]))

(defn image-command
  [path id cols rows]
  (str "\u001b_Ga=T,U=1,q=2,f=100,t=f,i=" id ",c=" cols ",r=" rows ";"
       (.encodeToString (java.util.Base64/getEncoder) (.getBytes (str path) "UTF-8")) "\u001b\\"))

(defn image-lines [cols rows] (vec (repeat rows (apply str (repeat cols placeholder)))))

(defn png-paths
  [line]
  (vec (re-seq #"(?<=^|\s)(?:/|~/)[^\s]+\.png(?=$|\s)" (str line))))

(defn- target [t]
  (let [t (str/replace t #"^file:" "")]
    (cond (re-matches #"https?://\S+" t) {:url t}
          (re-matches #"(/|~/).+" t) {:path t})))

(defn thing-at
  [line col]
  (let [line (str line)
        col (max 0 (min col (dec (count line))))
        m (re-matcher #"\[\[([^\]]+)\](?:\[[^\]]*\])?\]" line)
        link (loop [] (when (.find m) (if (<= (.start m) col (dec (.end m))) (.group m 1) (recur))))]
    (if link
      (target link)
      (when (and (seq line) (not (Character/isWhitespace (.charAt line col))))
       (let [a (loop [i col] (if (and (pos? i) (not (Character/isWhitespace (.charAt line (dec i))))) (recur (dec i)) i))
             z (loop [i col] (if (and (< i (count line)) (not (Character/isWhitespace (.charAt line i)))) (recur (inc i)) i))
             w (str/replace (subs line a z) #"^[(\"'<]+|[.,;:!?)\"'>]+$" "")]
         (target w))))))

(defn ask-heading?
  [l ask]
  (boolean (re-find (re-pattern (str "^\\*\\* " (java.util.regex.Pattern/quote ask) "(\\s|$)")) l)))

(defn jump-index
  [vl thread ask outline]
  (let [idx (map-indexed vector vl)
        thread-heading? #(re-find #"^\* " %)
        start (if outline
                (some (fn [[i l]] (when (re-find (re-pattern (str "^\\* \\S+ " (java.util.regex.Pattern/quote thread) "(\\s|$)")) l) i)) idx)
                0)]
    (when start
      (or (when ask
            (some (fn [[i l]] (when (ask-heading? l ask) i))
                  (if outline
                    (take-while (fn [[_ l]] (not (thread-heading? l))) (drop (inc start) idx))
                    idx)))
          (when outline start)))))

(defn worker-number [id] (some-> (re-find #"\d+" (str id)) parse-long))

(defn workers-in-order
  [workers]
  (vec (sort-by (comp worker-number :id) workers)))

(defn- transcribed
  [workers]
  (filterv :conversation (workers-in-order workers)))

(defn latest-worker
  [{:keys [worker workers]}]
  (let [ws (transcribed workers)]
    (or (some #(when (= worker (:id %)) %) ws) (last ws))))

(defn worker-beside
  [workers id step]
  (let [ws (transcribed workers)
        i (first (keep-indexed #(when (= id (:id %2)) %1) ws))]
    (when i (get ws (+ i step)))))

(defn- day [ms]
  (when ms
    (.format (java.time.format.DateTimeFormatter/ofPattern "MMM d" java.util.Locale/ENGLISH)
             (.atZone (java.time.Instant/ofEpochMilli ms) (java.time.ZoneId/systemDefault)))))

(defn workers-line
  [workers id]
  (str "Workers  "
       (str/join " · " (for [{wid :id :keys [state started-at]} (workers-in-order workers)]
                          (str/join " " (remove nil? [(if (= id wid) (str "[" wid "]") wid)
                                                      (some-> state name) (day started-at)]))))))

;; ---------------------------------------------------------------------------
;; Agent Page views: MAP column, unified QUEUE column, Goal / Plan / Ready pages
;; ---------------------------------------------------------------------------

(defn- clip-str [s n]
  (let [s (str/replace (str s) #"\s+" " ")
        n (max 4 n)]
    (if (> (count s) n) (str (subs s 0 (dec n)) "…") s)))

(defn- goal-strip-str [strip]
  (apply str (for [{:keys [state]} strip]
               (case (some-> state keyword)
                 :done "■"
                 :running "◐"
                 :needs-you "?"
                 :stopped "!"
                 "□"))))

(defn- item-state-glyph [st]
  (case (some-> st keyword)
    :done "✓"
    :running "◐"
    :needs-you "?"
    :stopped "!"
    :ready "·"
    :waiting "□"
    "·"))

(defn- item-state-tone [st]
  (case (some-> st keyword)
    :done :done
    :running :working
    :needs-you :on-you
    :stopped :stuck
    :ready :quiet
    :waiting :quiet
    :quiet))

(defn map-lines
  "Left MAP column from QUEUE: Desk status, active Goals with square progress
  strips and expanded items for EXPANDED-GOAL, plus Loose and Closed counts."
  [queue expanded-goal width]
  (let [w (max 20 width)
        desk (:desk queue)
        plans-n (count (:plans queue))
        desk-status (cond (pos? plans-n) (str plans-n (if (= 1 plans-n) " plan" " plans"))
                          :else (name (or (:status desk) :idle)))
        desk-tone (cond (= "paused" desk-status) :stuck
                        (pos? plans-n) :on-you
                        :else :working)
        goals (filter #(= :active (some-> (:state %) keyword)) (:goals queue))
        expanded (or expanded-goal (:id (first goals)))
        counts (:counts queue)
        rows (transient [])]
    (conj! rows ["MAP" nil [:section-head "MAP" ""]])
    (conj! rows [(str "◉ Desk " desk-status) {:kind :desk}
                 {:id "Desk" :title desk-status :right "" :status desk-tone}])
    (conj! rows ["" nil nil])
    (if (empty? goals)
      (conj! rows ["  No active goals" nil [:calm "No active goals"]])
      (doseq [{:keys [id title strip counts items]} goals
              :let [note (cond (pos? (:stopped counts 0)) (str (:stopped counts) " stopped")
                               (pos? (:needs-you counts 0)) (str (:needs-you counts) " needs you")
                               (pos? (:running counts 0)) (str (:running counts) " running")
                               (and (pos? (:total counts 0)) (= (:done counts 0) (:total counts 0))) "all done"
                               :else (str (:ready counts 0) " ready"))
                    tone (cond (pos? (:stopped counts 0)) :stuck
                               (pos? (:needs-you counts 0)) :on-you
                               (pos? (:running counts 0)) :working
                               (and (pos? (:total counts 0)) (= (:done counts 0) (:total counts 0))) :done
                               :else :quiet)]]
        (conj! rows [(clip-str (str id " " title) w)
                     {:kind :goal :id id}
                     {:id id :title title :right "" :status tone}])
        (conj! rows [(clip-str (str "  " (goal-strip-str strip) " " note) w)
                     {:kind :goal :id id}
                     [:calm (str (goal-strip-str strip) " " note)]])
        (when (= id expanded)
          (doseq [{:keys [item-key title state after-keys thread] iid :id} items
                  :let [ik (or item-key iid)
                        after-s (when (seq after-keys) (str " after " (str/join " " after-keys)))
                        line (clip-str (str "  " (item-state-glyph state) " " ik " " title after-s) w)]]
            (conj! rows [line
                         {:kind :item :id iid :thread thread :goal id :item-key ik}
                         {:id ik :title (str title (or after-s "")) :right "" :status (item-state-tone state)}])))
        (conj! rows ["" nil nil])))
    (let [loose-line (str "Loose · " (:loose counts 0))
          closed-line (str "Closed this week · " (:closed-this-week counts 0))]
      (conj! rows [loose-line {:kind :loose} {:id "Loose" :title (str (:loose counts 0) " items") :right "" :status :quiet}])
      (conj! rows [closed-line nil [:calm closed-line]]))
    (let [xs (persistent! rows)]
      {:lines (mapv first xs) :targets (mapv second xs) :doc (mapv #(nth % 2) xs)})))

(defn- queue-row-line
  [glyph label body right width]
  (let [r (str right)
        prefix (str glyph " " label " ")
        bw (max 8 (- width (count prefix) (max 4 (count r)) 2))
        body (clip-str body bw)]
    (str prefix (format (str "%-" bw "s") body) " " (format (str "%" (max 4 (count r)) "s") r))))

(defn queue-lines
  "Middle QUEUE column from QUEUE: digest line, NEEDS YOU (or calm state),
  RUNNING, READY TO START, DONE UNREAD, optional loose/quiet and archived rows,
  and key hint. Returns {:lines :ids :entries :doc}."
  [queue width {:keys [age-fn show-archived archived-rows show-loose loose-rows]}]
  (let [w (max 34 width)
        age-of (or age-fn (constantly ""))
        {:keys [needs-you running ready done-unread calm? calm-line digest stewardship]} queue
        rows (transient [])]
    (when (seq digest)
      (conj! rows [(clip-str (str "Desk: " digest) w) nil nil [:calm (str "Desk: " digest)]])
      (conj! rows ["" nil nil nil]))
    (conj! rows ["NEEDS YOU" nil nil [:section-head "NEEDS YOU" (str (count needs-you))]])
    (if calm?
      (conj! rows [(or calm-line "Nothing needs you.") nil nil [:calm (or calm-line "Nothing needs you.")]])
      (doseq [{:keys [kind ask-kind glyph label text title thread blocking-count gates diff-stat updated-at] :as it} needs-you
              :let [blk (when (pos? (or blocking-count 0)) (str " [blocks " blocking-count "]"))
                    r-age (or (age-of updated-at) "")
                    k (keyword kind)
                    prefix (case k
                             :trouble "! "
                             :plan "◈ "
                             (if (= :review (some-> ask-kind keyword)) "◆ " "? "))
                    body (str (or text title) blk)
                    doc-title (str prefix body)
                    tone (case k :trouble :stuck :on-you)
                    entry-id (or thread (:id it))
                    sub-meta (str/join " · "
                                       (remove nil?
                                               [(:summary diff-stat)
                                                (format-gates gates)]))]]
        (conj! rows [(queue-row-line (or glyph "?") (or label thread "loose") body r-age w)
                     entry-id it
                     {:id (or label thread "?") :title doc-title :right r-age :status tone :unseen true}])
        (when-not (str/blank? sub-meta)
          (let [gs (str "  " sub-meta)]
            (conj! rows [(clip-str gs w) nil nil [:calm gs]])))))
    (when (seq running)
      (conj! rows ["" nil nil nil])
      (conj! rows ["RUNNING" nil nil [:section-head "RUNNING" (str (count running))]])
      (doseq [{:keys [label title phase note updated-at thread] :as it} running
              :let [r-age (or (age-of updated-at) "")
                    body (str/join " · " (remove str/blank? [(when phase (name phase)) (or note title)]))]]
        (conj! rows [(queue-row-line "●" (or label thread "loose") body r-age w)
                     thread it
                     {:id (or label thread) :title body :right r-age :status :working}])))
    (when (seq ready)
      (conj! rows ["" nil nil nil])
      (conj! rows ["READY TO START" nil nil [:section-head "READY TO START" (str (count ready))]])
      (doseq [{:keys [id label title by severity blocking-count] :as it} ready
              :let [meta-r (str/join " · " (remove nil? [(when by (str "by " by))
                                                         (some-> severity name)
                                                         (when (pos? (or blocking-count 0)) (str "blocks " blocking-count))]))]]
        (conj! rows [(queue-row-line "○" (or label "loose") title meta-r w)
                     id it
                     {:id (or label id) :title title :right meta-r :status :quiet}])))
    (when (seq done-unread)
      (conj! rows ["" nil nil nil])
      (conj! rows ["DONE, UNREAD" nil nil [:section-head "DONE, UNREAD" (str (count done-unread))]])
      (doseq [{:keys [label title landed updated-at thread] :as it} done-unread
              :let [r-age (or (age-of updated-at) "")
                    body (str title (when landed (str " · landed " (subs landed 0 (min 8 (count landed))))))]]
        (conj! rows [(queue-row-line "✓" (or label thread "loose") body r-age w)
                     thread it
                     {:id (or label thread) :title body :right r-age :status :done :unseen true}])))
    (when (seq stewardship)
      (let [shown-stew (vec (take 4 stewardship))]
        (conj! rows ["" nil nil nil])
        (conj! rows ["STEWARDSHIP" nil nil [:section-head "STEWARDSHIP" (str (count shown-stew))]])
        (doseq [{:keys [text thread]} shown-stew]
          (conj! rows [(clip-str (str "  ! " text) w) thread nil [:calm (str "! " text)]]))))
    (when (seq loose-rows)
      (conj! rows ["" nil nil nil])
      (conj! rows [(str "  " (if show-loose "▾" "▸") " " (count loose-rows) " loose / quiet")
                   :loose nil [:archived (count loose-rows) show-loose (str (count loose-rows) " loose / quiet")]])
      (when show-loose
        (doseq [r loose-rows]
          (conj! rows [(row-line r w) (:id r) {:kind :loose :thread (:id r)} (row-doc r)]))))
    (when (seq archived-rows)
      (conj! rows ["" nil nil nil])
      (conj! rows [(str "  " (if show-archived "▾" "▸") " " (count archived-rows) " archived")
                   :archived nil [:archived (count archived-rows) show-archived]])
      (when show-archived
        (doseq [r archived-rows]
          (conj! rows [(row-line r w) (:id r) {:kind :archived :thread (:id r)} (row-doc r)]))))
    (let [legend "j/k move · h/l cols · g o goal · g? keys"]
      (conj! rows ["" nil nil nil])
      (conj! rows [legend nil nil [:legend legend]]))
    (let [xs (persistent! rows)]
      {:lines (mapv first xs)
       :ids (mapv second xs)
       :entries (mapv #(nth % 2) xs)
       :doc (mapv #(nth % 3) xs)})))

(defn- pack-doc-items [items]
  (loop [[it & more] items i 0 ls (transient []) out (transient [])]
    (if (nil? it)
      {:lines (persistent! ls) :items (persistent! out)}
      (let [n (count (:lines it))]
        (recur more (+ i n)
               (reduce conj! ls (:lines it))
               (conj! out (assoc (dissoc it :lines) :start i :end (+ i n))))))))

(defn goal-doc-page
  "Right-column Goal view: header, Done when, NOW / NEXT / LATER topological
  waves computed from :after, and LOG."
  [goal cols]
  (if-not goal
    (pack-doc-items [{:lines ["No goal selected."] :kind :prose :depth 0 :indent 0 :s ["No goal selected." ""]}])
    (let [{:keys [id title done-when moving-summary waves log state]} goal
          blank0 {:lines [""] :kind :blank :depth 0}
          items (transient [])]
      (conj! items {:lines (wrap-item-line (str "* GOAL " id " " title "  " moving-summary) cols)
                    :kind :heading :depth 0 :tone (if (= :closed (keyword state)) :archived :working)
                    :s [(str id " " title) (or moving-summary "") ""]})
      (when done-when
        (conj! items {:lines (wrap-item-line (str "  Done when: " done-when) cols)
                      :kind :kv :depth 0 :s ["Done when" done-when]}))
      (doseq [[wkey wlabel] [[:now "NOW"] [:next "NEXT"] [:later "LATER"]]
              :let [xs (get waves wkey)]
              :when (seq xs)]
        (conj! items blank0)
        (conj! items {:lines [(str "** " wlabel)] :kind :section :depth 0 :indent 0 :s [wlabel (str (count xs))]})
        (doseq [{:keys [item-key title state after-keys landed] iid :id} xs
                :let [ik (or item-key iid)
                      after-s (when (seq after-keys) (str "  after " (str/join ", " after-keys)))
                      land-s (when landed (str " · landed " (subs landed 0 (min 8 (count landed)))))
                      line (str "   " (item-state-glyph state) " " ik " " title land-s after-s)]]
          (conj! items {:lines (wrap-item-line line cols)
                        :kind :prose :depth 0 :indent 0 :tone (item-state-tone state)
                        :s [(str (item-state-glyph state) " " ik " " title land-s (or after-s "")) ""]})))
      (conj! items blank0)
      (conj! items {:lines ["** LOG"] :kind :section :depth 0 :indent 0 :s ["LOG" (str (count log))]})
      (if (empty? log)
        (conj! items {:lines ["   nothing yet"] :kind :prose :depth 0 :indent 0 :s ["nothing yet" ""]})
        (doseq [{:keys [text]} (take-last 12 log)]
          (conj! items {:lines (wrap-item-line (str "   " text) cols)
                        :kind :prose :depth 0 :indent 0 :s [(str text) ""]})))
      (conj! items blank0)
      (conj! items {:lines (wrap-item-line "  Keys: h/l columns  j/k move  g o back to thread  g? keys" cols)
                    :kind :legend :depth 0 :s ["h/l columns  j/k move  g o back to thread  g? keys"]})
      (pack-doc-items (persistent! items)))))

(defn plan-doc-page
  "Right-column view for a Desk Goal-Plan proposal (accept / edit / defer)."
  [plan cols]
  (let [{:keys [id title done-when items goal]} plan
        ready-n (count (filter #(empty? (:after %)) items))
        blank0 {:lines [""] :kind :blank :depth 0}
        out (transient [])]
    (conj! out {:lines (wrap-item-line (str "* PLAN " id " " title "  " (count items) " items · " ready-n " ready") cols)
                :kind :heading :depth 0 :tone :on-you
                :s [(str "Plan " id " · " (or goal title)) (str (count items) " items · " ready-n " can start now") ""]})
    (when done-when
      (conj! out {:lines (wrap-item-line (str "  Done when: " done-when) cols)
                  :kind :kv :depth 0 :s ["Done when" done-when]}))
    (conj! out blank0)
    (doseq [{:keys [ref title after needs-call]} items
            :let [tag (cond needs-call "needs your call"
                            (seq after) (str "after " (str/join ", " after))
                            :else "ready")
                  line (str "  " ref "  " title "  [" tag "]")]]
      (conj! out {:lines (wrap-item-line line cols)
                  :kind :prose :depth 0 :indent 0 :s [line ""]}))
    (conj! out blank0)
    (conj! out {:lines (wrap-item-line (str "  Keys: a accept & start " ready-n "  e edit  d defer  x dismiss") cols)
                :kind :legend :depth 0 :s [(str "a accept & start " ready-n "  e edit  d defer  x dismiss")]})
    (pack-doc-items (persistent! out))))

(defn ready-doc-page
  "Right-column view for an unstarted Ready-to-start item (proposed follow-up)."
  [item cols]
  (let [{:keys [id label title why brief severity by evidence blocks blocks-labels goal]} item
        b-labels (or (not-empty blocks-labels) blocks)
        blank0 {:lines [""] :kind :blank :depth 0}
        out (transient [])]
    (conj! out {:lines (wrap-item-line (str "* READY " label " " title "  [" (name (or severity :medium)) "]") cols)
                :kind :heading :depth 0 :tone :quiet
                :s [(str label " · " title) (str (name (or severity :medium)) (when by (str " · filed by " by))) ""]})
    (when why
      (conj! out {:lines (wrap-item-line (str "  Why: " why) cols)
                  :kind :kv :depth 0 :s ["Why" why]}))
    (when (seq b-labels)
      (conj! out {:lines (wrap-item-line (str "  Links: blocks " (str/join ", " b-labels)) cols)
                  :kind :kv :depth 0 :s ["Links" (str "blocks " (str/join ", " b-labels))]}))
    (when-not (str/blank? brief)
      (conj! out blank0)
      (doseq [it (md-doc-items brief 2 0 cols)] (conj! out it)))
    (when evidence
      (conj! out {:lines (wrap-item-line (str "  Evidence: " evidence) cols)
                  :kind :kv :depth 0 :s ["Evidence" evidence]}))
    (conj! out blank0)
    (let [hints (str/join "  " (remove nil? ["a accept and start" "d defer" "x dismiss" (when goal "g o goal")]))]
      (conj! out {:lines (wrap-item-line (str "  Keys: " hints) cols)
                  :kind :legend :depth 0 :s [hints]}))
    (pack-doc-items (persistent! out))))
