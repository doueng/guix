(ns tern.utkik.view
  "Pure view renderers for Tern's minimal 2-pane Super-Agent Desk:
   1. Top pane (`*utkik chat*`): independently scrollable Conversation stream
      (or focused Mission detail view on RET, q back).
   2. Bottom Kaj-paired pane (`*utkik overview*`): pinned live dashboard (header,
      fleet/policy/providers/sensors, open gates, missions, external fleet) —
      never scrolls away. Messages are sent via Cmd+i popup."
  (:require [clojure.string :as str]
            [tern.doc :as doc]))

(def glyphs
  {:needs-you "●" :on-you "●" :stuck "✖" :working "◐" :quiet "✓" :done "✓" :archived "▪" :snoozed "◷"})

(def provider-filters
  [nil :agy :varv :claude :pi :replay])

(defn next-filter
  [f]
  (let [i (.indexOf ^java.util.List provider-filters f)]
    (if (neg? i) nil (get provider-filters (mod (inc i) (count provider-filters))))))

(defn- kw [x]
  (cond (keyword? x) x
        (string? x) (keyword x)
        :else nil))

(defn- one-line [s]
  (str/trim (str/replace (str s) #"\s+" " ")))

(defn- epoch-ms [ts]
  (cond (nil? ts) nil
        (number? ts) (long ts)
        :else (try (.toEpochMilli (java.time.Instant/parse (str ts)))
                   (catch Exception _ nil))))

(defn age
  [ts now-ms]
  (if-let [t (epoch-ms ts)]
    (let [s (max 0 (quot (- now-ms t) 1000))]
      (cond (< s 60) "now"
            (< s 3600) (str (quot s 60) "m")
            (< s 86400) (str (quot s 3600) "h")
            :else (str (quot s 86400) "d")))
    ""))

(defn clock-hm
  [ts]
  (if-let [ms (epoch-ms ts)]
    (.format (java.time.format.DateTimeFormatter/ofPattern "HH:mm")
             (.atZone (java.time.Instant/ofEpochMilli ms) (java.time.ZoneId/systemDefault)))
    "--:--"))

(defn attention-tone
  [att]
  (case (kw att)
    (:needs-you :on-you) :on-you
    :stuck :stuck
    :working :working
    (:quiet :done) :done
    :archived :archived
    :snoozed :snoozed
    :quiet))

(defn gate-open?
  [m]
  (when-let [g (:gate m)]
    (= :open (kw (:state g)))))

(defn mission-provider
  [m]
  (or (some-> (last (:runs m)) :provider kw name)
      "—"))

(defn mission-by-id
  [state id]
  (when (and state id)
    (some #(when (= (str id) (str (:id %))) %) (:missions state))))

(defn- matches-filter?
  [m provider-filter query]
  (let [p-ok (or (nil? provider-filter)
                 (= (kw provider-filter) (kw (mission-provider m))))
        q (some-> query one-line str/lower-case not-empty)
        q-ok (or (nil? q)
                 (some #(str/includes? (str/lower-case (one-line %)) q)
                       [(:id m) (:title m) (:project m) (mission-provider m) (some-> (:phase m) name)]))]
    (and p-ok q-ok)))

;; ---------------------------------------------------------------------------
;; Glass document builder — guarantees 1-to-1 line coverage between text & doc
;; ---------------------------------------------------------------------------

(defn- new-builder [] (transient []))

(defn- add-entry! [b text-lines block-fn target]
  (conj! b {:lines (vec text-lines) :block-fn block-fn :target target}))

(defn- add-blank! [b]
  (add-entry! b [""] (fn [line _] (doc/block :blank line {})) nil))

(defn- add-heading! [b {:keys [tone title pill badge]} target]
  (let [s (str "* " (when badge (str "[" badge "] ")) title (when (seq pill) (str "  " pill)))]
    (add-entry! b [s]
                (fn [line _] (doc/block :heading line {:tone tone} title (or pill "") (or badge "")))
                target)))

(defn- add-section! [b {:keys [title note folded? indent depth] :or {indent 0 depth 0}} target]
  (let [s (str (apply str (repeat (+ 2 indent) "*")) " " title (when (seq note) (str "  " note)))]
    (add-entry! b [s]
                (fn [line _]
                  (doc/block :section line {:depth depth :indent indent
                                            :flags (if folded? doc/flag-folded 0)}
                             title (or note "")))
                target)))

(defn- add-kv! [b k v & [{:keys [tone depth target] :or {depth 0}}]]
  (add-entry! b [(str "  " k ": " v)]
              (fn [line _] (doc/block :kv line {:tone tone :depth depth} k v))
              target))

(defn- add-row! [b {:keys [id title right source tone unseen?]} target]
  (let [g (get glyphs tone "·")
        text (str (if unseen? "•" " ") g " " id " " (when (seq source) (str "[" source "] ")) title (when (seq right) (str "  " right)))]
    (add-entry! b [text]
                (fn [line _]
                  (doc/block :row line {:tone tone :flags (if unseen? doc/flag-unseen 0)}
                             (str id) (one-line title) (str (or right "")) (str (or source ""))))
                target)))

(defn- add-card! [b {:keys [kind id title depth] :or {depth 1}} target]
  (add-entry! b [(str "** " id " " title " [" (name (or kind :choice)) "]")]
              (fn [line _] (doc/block :card line {:tone (or kind :choice) :depth depth} (str id) (one-line title)))
              target))

(defn- add-option! [b {:keys [n text recommended? picked? depth] :or {depth 1}} target]
  (let [flags (bit-or (if recommended? doc/flag-recommended 0) (if picked? doc/flag-picked 0))
        line-s (str "   " n ". " text (when recommended? " (recommended)") (when picked? " <- picked"))]
    (add-entry! b [line-s]
                (fn [line _] (doc/block :option line {:depth depth :flags flags} (str n ".") (one-line text)))
                target)))

(defn- add-prose! [b text & [{:keys [bullet indent depth target] :or {bullet "" indent 0 depth 0}}]]
  (add-entry! b [(str (apply str (repeat indent " ")) bullet text)]
              (fn [line _] (doc/block :prose line {:depth depth :indent indent} (str text) (str bullet)))
              target))

(defn- add-progress! [b time kind text & [{:keys [depth target] :or {depth 0}}]]
  (add-entry! b [(str "  " time "  " kind "  " text)]
              (fn [line _] (doc/block :progress line {:depth depth} (str time) (str kind) (str text)))
              target))

(defn- add-code! [b label body-text & [{:keys [depth max-lines target] :or {depth 0 max-lines 24}}]]
  (let [raw-lines (str/split-lines (str/trimr (str body-text)))
        trimmed (if (> (count raw-lines) max-lines)
                  (into [(str "… (" (- (count raw-lines) max-lines) " earlier lines)")]
                        (take-last max-lines raw-lines))
                  raw-lines)
        body (str/join "\n" trimmed)
        text-lines (into [(str "╭─ " (or label "output"))] (map #(str "│ " %) trimmed))]
    (add-entry! b text-lines
                (fn [line n] (doc/block :code line {:lines n :depth depth} (str (or label "output")) body))
                target)))

(defn- add-legend! [b text & [{:keys [depth] :or {depth 0}}]]
  (add-entry! b [(str "  " text)]
              (fn [line _] (doc/block :legend line {:depth depth} text))
              nil))

(defn- finish-doc [b]
  (let [entries (persistent! b)]
    (loop [[e & more] entries
           line 0
           lines (transient [])
           blocks (transient [])
           targets (transient {})]
      (if (nil? e)
        (let [ls (persistent! lines)]
          {:lines ls
           :text (str/join "\n" ls)
           :doc (persistent! blocks)
           :targets (persistent! targets)})
        (let [n (count (:lines e))
              blk (doc/with-runs ((:block-fn e) line n))
              t (:target e)
              lines' (reduce conj! lines (:lines e))
              targets' (if t (reduce #(assoc! %1 %2 t) targets (range line (+ line n))) targets)]
          (recur more (+ line n) lines' (conj! blocks blk) targets'))))))

;; ---------------------------------------------------------------------------
;; Formatting helpers
;; ---------------------------------------------------------------------------

(defn- urgency-pill
  [{:keys [needs-you stuck working quiet] :or {needs-you 0 stuck 0 working 0 quiet 0}}]
  (cond
    (pos? needs-you) [:on-you (str needs-you " need you")]
    (pos? stuck) [:stuck (str stuck " stuck")]
    (pos? working) [:working (str working " working")]
    (pos? quiet) [:done (str quiet " ready")]
    :else [:done "all clear"]))

(defn- fleet-and-policy-summary
  [{:keys [needs-you stuck working quiet archived] :or {needs-you 0 stuck 0 working 0 quiet 0 archived 0}}
   {:keys [accept-mode default-provider architect-provider implementer-provider]}]
  (str "● " needs-you " need you · ✖ " stuck " stuck · ◐ " working " working · ✓ " quiet " quiet"
       (when (pos? archived) (str " · ▪ " archived " arch"))
       "   "
       (str/join " · "
                 (remove nil?
                         [(when accept-mode (str "mode:" (name (kw accept-mode))))
                          (when default-provider (str "default:" (name (kw default-provider))))
                          (when architect-provider (str "arch:" (name (kw architect-provider))))
                          (when implementer-provider (str "impl:" (name (kw implementer-provider))))]))))

(defn- provider-chip
  [{:keys [id healthy rate-limited can-workspace can-fork can-steer]}]
  (let [caps (remove nil? [(when can-steer "steer") (when can-fork "fork") (when can-workspace "ws")])
        cap-s (if (seq caps) (str "(" (str/join "," caps) ")") "")
        warn (cond rate-limited "!" (false? healthy) "!down" :else "")]
    (str (name (kw id)) cap-s warn)))

(defn- providers-and-sensors
  [providers {:keys [updated-at agy varv]} now-ms]
  (let [p-str (if (seq providers)
                (str/join " · " (map provider-chip (sort-by #(str (:id %)) providers)))
                "none")
        na (count agy)
        nv (count varv)
        s-str (if (or updated-at (pos? na) (pos? nv))
                (str "agy:" na " varv:" nv (when updated-at (str " (" (age updated-at now-ms) ")")))
                "unsynced (S)")]
    (str p-str "   |   " s-str)))

(defn- speaker-tag
  [{:keys [from text]}]
  (let [f (kw from)
        low (str/lower-case (str text))]
    (cond
      (contains? #{:owner :you :human} f) "you"
      (= :system f) (cond (or (str/includes? low "error") (str/includes? low "fail")) "error"
                          (str/includes? low "stuck") "stuck"
                          (str/includes? low "approv") "ask"
                          :else "system")
      (= :utkik f) (cond (str/starts-with? (str text) "✓ ") "utkik"
                         (or (str/starts-with? (str text) "✖ ")
                             (str/starts-with? low "error")
                             (str/starts-with? low "desk assistant error")
                             (str/includes? low " failed ")) "error"
                         (str/starts-with? (str text) "● ") "ask"
                         :else "utkik")
      :else (or (some-> f name) "utkik"))))

(defn- add-conversation-entry! [b msg]
  (let [tm (clock-hm (:at msg))
        who (speaker-tag msg)
        mid (:mission-id msg)
        target (when mid {:kind :mission :id mid})
        raw-lines (str/split-lines (str/trimr (str (:text msg))))
        raw-lines (if (seq raw-lines) raw-lines [""])]
    (doseq [[idx line] (map-indexed vector raw-lines)]
      (let [prefix (when (and (zero? idx) mid (not (str/includes? line (str mid))))
                     (str "[" mid "] "))]
        (add-progress! b
                       (if (zero? idx) tm "")
                       (if (zero? idx) who "")
                       (str prefix line)
                       {:target target})))))

(defn- add-open-gate-card! [b m {:keys [full-spec?]}]
  (let [gate (:gate m)
        mid (:id m)
        kind (or (kw (:kind gate)) :approval)
        target {:kind :gate :mission-id mid :gate gate}]
    (add-card! b {:kind kind :id (str mid " · v" (or (:version gate) 1))
                  :title (str (or (:title gate) "Decision needed")
                              (when (and (not full-spec?) (:title m)) (str " — " (:title m))))}
               target)
    (when-not (str/blank? (str (:details gate)))
      (add-prose! b (one-line (:details gate)) {:depth 1 :target target}))
    (when (and full-spec? (not (str/blank? (str (:spec gate)))))
      (add-code! b "Plan" (:spec gate) {:depth 1 :max-lines 40 :target target}))
    (doseq [[i opt] (map-indexed vector (:options gate))]
      (let [n (inc i)
            label (if (map? opt) (or (:label opt) (:text opt) (pr-str opt)) (str opt))]
        (add-option! b {:n n :text label :depth 1}
                     {:kind :option :mission-id mid :option n :label label})))
    (add-legend! b (str "A approve  "
                        (when (seq (:options gate)) "1-9 pick  ")
                        "D dismiss"
                        (when-not full-spec? (str "  RET open " mid)))
                 {:depth 1})))

(defn- mission-row-spec [m now-ms selected-mission]
  (let [att (kw (:attention m))
        tone (attention-tone att)
        q-cnt (count (:queue m))
        r-cnt (count (:runs m))
        g-tag (when (gate-open? m) (str "  <- " (name (or (kw (get-in m [:gate :kind])) :gate))))
        q-tag (when (pos? q-cnt) (str " (+" q-cnt "q)"))
        sel-tag (when (= (str selected-mission) (str (:id m))) " ▸")
        phase (some-> (:phase m) kw name)
        right (str/join " · " (remove str/blank? [phase (when (pos? r-cnt) (str r-cnt "r")) (age (:updated-at m) now-ms)]))]
    {:id (str (:id m) sel-tag)
     :title (str (one-line (:title m)) q-tag g-tag)
     :right right
     :source (mission-provider m)
     :tone tone
     :unseen? (contains? #{:needs-you :stuck} att)}))

(defn- sensor-tone [status]
  (case (kw status)
    (:on-you :needs-you :waiting :needs-decision) :on-you
    (:stuck :failed :error) :stuck
    (:working :running) :working
    (:done :quiet) :done
    :quiet))

;; ---------------------------------------------------------------------------
;; Window 1: Pinned Overview (`*utkik overview*`) — NEVER scrolls away!
;; ---------------------------------------------------------------------------

(defn overview-view
  "Renders Window 1 (`*utkik overview*`): live fleet/policy/providers/sensors
   strip, pinned open gates, interactive missions, and external fleet."
  [state {:keys [now-ms show-archived? show-sensors? filter-provider query selected-mission error]
          :or {now-ms (System/currentTimeMillis)
               show-archived? false
               show-sensors? false}}]
  (let [b (new-builder)]
    (if-not state
      (do
        (add-heading! b {:tone :working :title "Super-Agent Desk" :pill (if error "offline" "connecting…") :badge "utkik"} nil)
        (add-prose! b (or error "Connecting to local utkik daemon (`utkik serve`)…"))
        (finish-doc b))
      (let [counts (:counts state)
            [pill-tone pill-text] (if error [:stuck "offline"] (urgency-pill counts))
            missions (filterv #(matches-filter? % filter-provider query) (:missions state))
            active (filterv #(not (:archived %)) missions)
            archived (filterv :archived missions)
            gated (filterv gate-open? active)
            snap (:fleet-snapshot state)
            sensor-items (vec (concat (:agy snap) (:varv snap)))
            fleet-tone (cond (pos? (:needs-you counts 0)) :on-you
                             (pos? (:stuck counts 0)) :stuck
                             :else :quiet)]
        (add-heading! b {:tone pill-tone :title "Super-Agent Desk" :pill pill-text :badge "utkik"} nil)
        (add-kv! b "Overview" (fleet-and-policy-summary counts (:policy state)) {:tone fleet-tone})
        (add-kv! b "Fleet" (providers-and-sensors (:providers state) snap now-ms))
        (when (or filter-provider (not (str/blank? (str query))))
          (add-kv! b "Filter"
                   (str/join "  " (remove nil? [(when filter-provider (str "provider:" (name filter-provider)))
                                                (when-not (str/blank? (str query)) (str "search:/" query "/"))]))
                   {:tone :on-you}))

        ;; Pinned Open Gates
        (when (seq gated)
          (add-section! b {:title "Needs You"
                           :note (str (count gated) " open gate" (when (not= 1 (count gated)) "s"))} nil)
          (doseq [m gated]
            (add-open-gate-card! b m {:full-spec? false})))

        ;; Missions
        (add-section! b {:title "Missions"
                         :note (str (count active) " active"
                                    (when (pos? (count archived)) (str " · " (count archived) " archived")))} nil)
        (if (seq active)
          (doseq [m active]
            (add-row! b (mission-row-spec m now-ms selected-mission) {:kind :mission :id (:id m)}))
          (add-prose! b "No active missions. Press Cmd+i anywhere to message your Super-Agent."))
        (when (seq archived)
          (add-section! b {:title (str (count archived) " archived")
                           :folded? (not show-archived?)
                           :indent 1}
                        {:kind :archived-toggle})
          (when show-archived?
            (doseq [m archived]
              (add-row! b (mission-row-spec m now-ms selected-mission) {:kind :mission :id (:id m)}))))

        ;; External Fleet (collapsed by default so Overview stays compact)
        (when (seq sensor-items)
          (add-section! b {:title "External Fleet"
                           :note (str (count (:agy snap)) " agy · " (count (:varv snap)) " varv  (RET toggles)")
                           :folded? (not show-sensors?)}
                        {:kind :sensors-toggle})
          (when show-sensors?
            (doseq [item (take 8 sensor-items)]
              (add-row! b {:id (or (:handle item) "—")
                           :title (or (:title item) "")
                           :right (or (some-> (:status item) kw name) "")
                           :source (or (some-> (:source item) kw name) "sensor")
                           :tone (sensor-tone (:status item))
                           :unseen? (= :on-you (sensor-tone (:status item)))}
                        {:kind :sensor :item item}))))

        (add-blank! b)
        (add-legend! b "Cmd+i message  RET open  A approve  S sync  x cancel  R retry  g m mode  M-j/k scroll  o switch  g ? help")
        (finish-doc b)))))

;; ---------------------------------------------------------------------------
;; Window 2: Independent Conversation (`*utkik chat*`) — scrolls on its own!
;; ---------------------------------------------------------------------------

(defn chat-view
  "Renders the top pane (`*utkik chat*`): live Super-Agent conversation stream."
  [state {:keys [max-messages]
          :or {max-messages 60}}]
  (let [b (new-builder)
        desk-msgs (vec (:desk state))
        shown-msgs (vec (take-last max-messages desk-msgs))
        note (str (if (> (count desk-msgs) max-messages)
                    (str "last " max-messages " of " (count desk-msgs))
                    (str (count desk-msgs) " message" (when (not= 1 (count desk-msgs)) "s")))
                  " · Cmd+i to write")]
    (add-section! b {:title "Conversation" :note note} nil)
    (if (seq shown-msgs)
      (doseq [msg shown-msgs]
        (add-conversation-entry! b msg))
      (add-prose! b "Press Cmd+i anywhere to talk to your Super-Agent. Questions stay in chat; tasks auto-route to the best provider/model."))
    (finish-doc b)))

;; ---------------------------------------------------------------------------
;; Window 2 (Mission Drill-Down): Focused Mission Detail (`*utkik chat*`)
;; ---------------------------------------------------------------------------

(defn mission-view
  "Renders a single Mission's unified multi-run view inside Window 2 while
   Window 1 (`*utkik overview*`) stays pinned at top."
  [state mission-id {:keys [now-ms] :or {now-ms (System/currentTimeMillis)}}]
  (let [b (new-builder)
        m (mission-by-id state mission-id)]
    (if-not m
      (do
        (add-heading! b {:tone :stuck :title (str "Mission " mission-id " not found") :pill "gone" :badge "utkik"} nil)
        (add-prose! b "Press q to return to Conversation.")
        (finish-doc b))
      (let [att (kw (:attention m))
            phase (or (some-> (:phase m) kw name) "unknown")
            runs (vec (:runs m))
            queue (vec (:queue m))
            timeline (vec (:timeline m))]
        (add-heading! b {:tone (attention-tone att)
                         :title (str (:id m) " · " (one-line (:title m)))
                         :pill phase
                         :badge (mission-provider m)}
                      {:kind :mission :id (:id m)})
        (add-kv! b "Status" (str (get glyphs att "·") " " phase " · " (count runs) " run" (when (not= 1 (count runs)) "s")
                                 " · updated " (age (:updated-at m) now-ms)
                                 (when (:project m) (str " · " (:project m)))))
        (when (seq queue)
          (add-kv! b "Queue" (str (count queue) " queued follow-up" (when (not= 1 (count queue)) "s")) {:tone :working}))

        (when (gate-open? m)
          (add-section! b {:title "Open Gate" :note (str "v" (or (get-in m [:gate :version]) 1))} nil)
          (add-open-gate-card! b m {:full-spec? true}))

        (add-section! b {:title "Runs" :note (str (count runs) " total")} nil)
        (if (seq runs)
          (doseq [r runs]
            (let [prov (or (some-> (:provider r) kw name) "?")
                  mdl (when-not (str/blank? (str (:model r))) (str "/" (:model r)))
                  role (or (some-> (:role r) kw name) "worker")
                  st (or (some-> (:status r) kw name) "?")
                  rtone (case (kw (:status r))
                          :running :working
                          (:failed :error) :stuck
                          :done :done
                          :quiet)]
              (add-kv! b (:id r)
                       (str "[" prov mdl " · " role "] " st
                            (when-not (str/blank? (str (:route-reason r))) (str " · " (:route-reason r)))
                            (when-not (str/blank? (str (:external-ref r))) (str "  " (:external-ref r))))
                       {:tone rtone})
              (when-not (str/blank? (str (:error r)))
                (add-kv! b "Error" (one-line (:error r)) {:tone :stuck}))
              (when-not (str/blank? (str (:output r)))
                (add-code! b (str (:id r) " · " prov " · " st) (:output r) {:max-lines 24}))))
          (add-prose! b "No runs yet."))

        (when (seq queue)
          (add-section! b {:title "Queued Follow-ups" :note (str (count queue))} nil)
          (doseq [q queue]
            (add-prose! b (one-line (:text q)) {:bullet "· " :indent 1})))

        (when (seq timeline)
          (add-section! b {:title "Timeline" :note (str (count timeline) " events")} nil)
          (doseq [ev (take-last 25 timeline)]
            (add-progress! b (clock-hm (:at ev)) (speaker-tag ev) (one-line (:text ev)))))

        (add-blank! b)
        (add-legend! b (str "q back to chat  Cmd+i steer " (:id m) "  A approve  x cancel  R retry  M-j/k scroll  o switch"))

        (add-blank! b)
        (add-legend! b "Cmd+i message  RET open  A approve  S sync  x cancel  R retry  g m mode  M-j/k scroll  o switch  g ? help")
        (finish-doc b)))))

(defn first-action-line
  "Returns the line index of the first open gate or mission row, or nil."
  [view-doc]
  (let [targets (:targets view-doc)]
    (or (first (sort (keep (fn [[l t]] (when (#{:gate :option} (:kind t)) l)) targets)))
        (first (sort (keep (fn [[l t]] (when (= :mission (:kind t)) l)) targets))))))
