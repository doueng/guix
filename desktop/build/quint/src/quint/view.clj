(ns quint.view
  "Semantic --view projection for Quint/TLC traces and Mermaid statecharts,
  adapted from pstack's /statechart view layer.

  A view is a Clojure map:
    {:title  \"Human title\"
     :state  (fn [vars] \"Label\" | [\"Parent\" \"Child\"] | {\"Region\" \"State\"})
     :step   (fn [from to] \"reader-worded arrow\" | nil)
     :group  (fn [vars] \"phase-name\" | nil)
     :colors {\"phase-name\" \"fill:#...,stroke:#...\"}}

  Key invariants:
  - Identical projected state labels merge into one node, unless raw states
    under a label disagree on which rules they break, in which case the node is
    marked :may-break and a warning is emitted (breaks never silently blur).
  - Self-loops within a projected state label are suppressed unless split.
  - Charts with >20 edges emit a readability warning."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]))

(defn load-view
  "Load a view definition file evaluating to a map with at least :state."
  [path]
  (let [v (load-file (str (fs/absolutize path)))]
    (when-not (and (map? v) (fn? (:state v)))
      (throw (ex-info (str "quint.view: " path " must evaluate to a map with a :state function")
                      {:path path})))
    v))

(defn format-label
  "Normalize a :state projection value (string, hierarchical vector, or parallel
  region map) into a clean human-readable label."
  [v]
  (cond
    (string? v) v
    (sequential? v) (str/join " / " (map str v))
    (map? v) (str/join " | " (for [[k val] (sort-by (comp str key) v)]
                               (str (name k) ": " val)))
    (keyword? v) (name v)
    :else (str v)))

(defn- sanitize-mermaid
  [s]
  (-> (str s)
      (str/replace #"\"" "'")
      (str/replace #"[\r\n]+" " ")
      str/trim))

(defn render-trace
  "Project a Quint/TLC trace ({:states [...] :loop i} or vector of states) into
  plain-English steps using VIEW."
  [view trace & {:keys [rule]}]
  (let [states (if (map? trace) (:states trace) trace)
        loop-idx (when (map? trace) (:loop trace))
        state-fn (:state view)
        step-fn (:step view)
        labels (mapv #(format-label (state-fn %)) states)]
    (str/join
     "\n"
     (concat
      [(str (when rule (str "Broken rule `" rule "` — "))
            "shortest path (" (count states) " state" (when (not= 1 (count states)) "s") "):")]
      (map-indexed
       (fn [i lbl]
         (let [arrow (when (pos? i)
                       (let [from (nth states (dec i))
                             to (nth states i)
                             s (when step-fn (step-fn from to))]
                         (if (seq (str s)) (str " --[" s "]--> ") " --> ")))]
           (str "  " (inc i) ". " (or arrow "") lbl)))
       labels)
      (when (some? loop-idx)
        [(str "  -> loops back to step " (inc loop-idx) " (" (nth labels loop-idx) ")")])))))

(defn- merge-fault
  "Combine fault status across raw states sharing one projected label.
  Returns {:status :clean|:breaks|:may-break :rules #{...}}."
  [rule-sets]
  (let [non-empty (filter seq rule-sets)
        distinct-sets (set rule-sets)]
    (cond
      (empty? non-empty) {:status :clean :rules #{}}
      (= 1 (count distinct-sets)) {:status :breaks :rules (first distinct-sets)}
      :else {:status :may-break :rules (reduce into #{} non-empty)})))

(defn project-graph
  "Project one or more state sequences TRACES through VIEW. Optional :broken is
  a map {raw-state #{rule-name ...}}. Returns {:states [...] :edges [...] :warnings [...]}."
  [view traces & {:keys [broken max-arrows] :or {broken {} max-arrows 20}}]
  (let [state-fn (:state view)
        step-fn (:step view)
        group-fn (:group view)
        ;; Collect ordered unique labels, groups, and fault rule sets.
        raw-states (mapcat #(if (map? %) (:states %) %) traces)
        state-acc
        (reduce
         (fn [{:keys [order by-label] :as acc} st]
           (let [lbl (format-label (state-fn st))
                 grp (when group-fn (group-fn st))
                 br (set (get broken st))
                 order' (if (contains? by-label lbl) order (conj order lbl))]
             {:order order'
              :by-label (-> by-label
                            (update-in [lbl :groups] (fnil conj #{}) grp)
                            (update-in [lbl :rule-sets] (fnil conj []) br))}))
         {:order [] :by-label {}}
         raw-states)
        ids (into {} (map-indexed (fn [i lbl] [lbl (str "s" i)]) (:order state-acc)))
        nodes (vec
               (for [lbl (:order state-acc)
                     :let [{:keys [groups rule-sets]} (get (:by-label state-acc) lbl)
                           non-nil-groups (disj groups nil)
                           group (when (= 1 (count non-nil-groups)) (first non-nil-groups))
                           fault (merge-fault rule-sets)]]
                 {:id (ids lbl)
                  :label lbl
                  :group group
                  :fault fault}))
        edge-set
        (reduce
         (fn [acc tr]
           (let [sts (if (map? tr) (:states tr) tr)]
             (reduce
              (fn [acc [from to]]
                (let [fl (format-label (state-fn from))
                      tl (format-label (state-fn to))]
                  (if (= fl tl)
                    acc
                    (let [step-lbl (if step-fn (step-fn from to) :default)]
                      (if (nil? step-lbl)
                        acc
                        (let [lbl (when (not= :default step-lbl) (str step-lbl))
                              e {:from (ids fl) :to (ids tl) :label lbl}]
                          (if (some #{e} acc) acc (conj acc e))))))))
              acc
              (partition 2 1 sts))))
         []
         traces)
        warnings
        (vec
         (concat
          (for [{:keys [label fault]} nodes
                :when (= :may-break (:status fault))]
            (str "label \"" label "\" merges states with different rule outcomes ("
                 (str/join ", " (sort (:rules fault))) "); split :state so breaks stay distinct"))
          (when (> (count edge-set) max-arrows)
            [(str "chart has " (count edge-set) " arrows (> " max-arrows
                  "); coarsen :state or return nil from :step for routine transitions")])))]
    {:states nodes :edges edge-set :warnings warnings}))

(defn render-mermaid
  "Render projected TRACES as a Mermaid stateDiagram-v2. Returns
  {:mermaid str :states [...] :edges [...] :warnings [...]}."
  [view traces & opts]
  (let [{:keys [states edges warnings] :as proj} (apply project-graph view traces opts)
        colors (:colors view)
        class-id (fn [g] (str "grp_" (str/replace (str g) #"[^A-Za-z0-9_]" "_")))
        lines
        (concat
         (when-let [t (:title view)]
           ["---" (str "title: \"" (sanitize-mermaid t) "\"") "---"])
         ["stateDiagram-v2"]
         (for [w warnings] (str "  %% WARN: " (sanitize-mermaid w)))
         (for [{:keys [id label fault]} states
               :let [suffix (case (:status fault)
                              :breaks (str " [BREAKS: " (str/join ", " (sort (:rules fault))) "]")
                              :may-break (str " [MAY BREAK: " (str/join ", " (sort (:rules fault))) "]")
                              "")]]
           (str "  state \"" (sanitize-mermaid (str label suffix)) "\" as " id))
         (when (seq states)
           [(str "  [*] --> " (:id (first states)))])
         (for [{:keys [from to label]} edges]
           (if (seq label)
             (str "  " from " --> " to " : " (sanitize-mermaid label))
             (str "  " from " --> " to)))
         (when (seq colors)
           (for [[g style] (sort-by key colors)]
             (str "  classDef " (class-id g) " " style)))
         ["  classDef breaks fill:#fde2e4,stroke:#990f3d,stroke-width:2px"
          "  classDef mayBreak fill:#fff3cd,stroke:#b07d10,stroke-width:2px"]
         (for [{:keys [id group fault]} states
               :let [cls (case (:status fault)
                           :breaks "breaks"
                           :may-break "mayBreak"
                           (when (and group (contains? colors group)) (class-id group)))]
               :when cls]
           (str "  class " id " " cls)))]
    (assoc proj :mermaid (str (str/join "\n" lines) "\n"))))
