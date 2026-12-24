;; The jj tab (T260), loaded the first time #jj opens: the log graph of a
;; repo, a change with its description and diff, the op log, and actions
;; that show the jj command and ask before they run it.
(ns jj
  (:require [app :as app]
            [clojure.string :as str]))

(def page-step 60)
(def refresh-ms 15000)
(def shown-lines 3000)
(def highlight-max (* 300 1024))

(defn- jj [] (:jj @app/state))

(defn- put! [& kvs] (swap! app/state update :jj #(apply assoc % kvs)))

(defn- enc [s] (js/encodeURIComponent (str s)))

(defn- repo [] (or (:repo (jj)) (.getItem js/localStorage "jj-repo") ""))

(defn- error! [e] (put! :error (.-message e)))

;; Reading

(defn- node-count [rows] (count (filter :commit rows)))

(defn- sync-log!
  "Fetch the first LIMIT nodes again, or the next page when MORE?."
  [& [more?]]
  (let [{:keys [log revset]} (jj)
        have (node-count (:rows log))
        limit (if more? (+ have page-step) (max page-step have))
        from (if more? have 0)]
    (put! :loading true)
    (-> (app/request (str "/api/jj/log?repo=" (enc (repo)) "&from=" from "&limit=" limit
                          (when-not (str/blank? revset) (str "&revset=" (enc revset))))
                     {})
        (.then (fn [{:keys [rows more] r :repo}]
                 (put! :repo r :error nil
                       :log {:rows (if more? (into (vec (:rows log)) rows) rows) :more more :at (js/Date.now)})))
        (.catch error!)
        (.finally #(put! :loading false)))))

(defn- sync-repos! []
  (-> (app/request "/api/jj/repos" {})
      (.then (fn [{:keys [repos default]}]
               (let [saved (.getItem js/localStorage "jj-repo")
                     names (set (map :name repos))]
                 (put! :repos repos :repo (if (names saved) saved default))
                 (sync-log!))))
      (.catch error!)))

(defn- sync-change! [commit]
  (-> (app/request (str "/api/jj/change?repo=" (enc (repo)) "&commit=" (enc commit)) {})
      (.then (fn [c] (swap! app/state assoc-in [:jj :changes commit] c)))
      (.catch error!)))

(defn- sync-ops! []
  (-> (app/request (str "/api/jj/oplog?repo=" (enc (repo))) {})
      (.then (fn [{:keys [ops]}] (put! :ops ops)))
      (.catch error!)))

(defn- diff-key [commit path] [commit path])

(defn- read-stream!
  "Read the body of RESPONSE as it comes, keeping the text so far under K,
  repainted at most every 250 ms, so a big diff shows its start early."
  [k response]
  (let [reader (.getReader (.-body response))
        decoder (js/TextDecoder.)
        acc (atom "")
        shown (atom 0)
        show! (fn [done] (reset! shown (js/Date.now))
                (swap! app/state assoc-in [:jj :diffs k] {:text @acc :done done}))]
    (letfn [(step []
              (.then (.read reader)
                     (fn [chunk]
                       (if (.-done chunk)
                         (do (swap! acc str (.decode decoder)) (show! true))
                         (do (swap! acc str (.decode decoder (.-value chunk) #js {:stream true}))
                             (when (> (- (js/Date.now) @shown) 250) (show! false))
                             (step))))))]
      (step))))

(defn- load-diff! [commit path]
  (let [k (diff-key commit path)]
    (when-not (get-in (jj) [:diffs k])
      (swap! app/state assoc-in [:jj :diffs k] {:text "" :done false})
      (-> (js/fetch (str "/api/jj/diff?repo=" (enc (repo)) "&commit=" (enc commit) "&path=" (enc path)))
          (.then (fn [r]
                   (cond (not (.-ok r)) (.then (.text r) #(throw (js/Error. (str "Diff failed: " (.-status r) " " %))))
                         (.-body r) (read-stream! k r)
                         :else (.then (.text r) #(swap! app/state assoc-in [:jj :diffs k] {:text % :done true})))))
          (.catch (fn [e] (swap! app/state assoc-in [:jj :diffs k] {:error (.-message e) :done true})))))))

;; Actions

(defn- post! [path body]
  (app/request path {:method "POST" :headers {"Content-Type" "application/json"}
                     :body (js/JSON.stringify (clj->js (assoc body :repo (repo))))}))

(defn- plan!
  "Ask what ACTION would run, and show it for confirmation."
  [title action]
  (put! :sheet {:title title :action action :busy true})
  (-> (post! "/api/jj/plan" action)
      (.then (fn [plan] (put! :sheet {:title title :action action :plan plan})))
      (.catch (fn [e] (put! :sheet {:title title :action action :plan {:refused (.-message e)}})))))

(defn- after! [{:keys [op rev]}]
  (sync-log!)
  (sync-ops!)
  (swap! app/state update :jj dissoc :changes :diffs)
  (if (#{"abandon" "new" "edit" "undo"} op)
    (when (str/starts-with? (.. js/location -hash) "#jj/c/") (app/back! "#jj"))
    (when rev (sync-change! rev))))

(defn- run! []
  (let [{:keys [action]} (:sheet (jj))]
    (swap! app/state assoc-in [:jj :sheet :busy] true)
    (-> (post! "/api/jj/run" action)
        (.then (fn [{:keys [err out]}]
                 (put! :sheet nil :toast (or (first (remove str/blank? (str/split-lines (str err out)))) "Done"))
                 (js/setTimeout #(put! :toast nil) 5000)
                 (after! action)))
        (.catch (fn [e] (swap! app/state update-in [:jj :sheet] assoc :busy false :failed (.-message e)))))))

(defn- shell-word [s]
  (if (re-matches #"[A-Za-z0-9@%_+=:,./-]+" s) s (str "'" (str/replace s "'" "'\\''") "'")))

(defn- sheet-view [{:keys [title plan busy failed]}]
  [:div.jj-sheet {:role "dialog" :aria-label title}
   [:div.jj-card
    [:h2 title]
    (when-let [argv (:argv plan)] [:pre.jj-cmd (str/join " " (map shell-word argv))])
    (for [w (:warnings plan)] [:p.jj-warn {:replicant/key w} w])
    (when-let [r (:refused plan)] [:p.jj-refused r])
    (when failed [:p.jj-refused failed])
    [:div.jj-btns
     [:button.jj-cancel {:type "button" :on {:click #(put! :sheet nil)}} "Cancel"]
     [:button.send {:type "button" :disabled (or busy (:refused plan) (nil? (:argv plan)))
                    :on {:click run!}} (if busy "…" "Run")]]]])

;; The log

(defn- short-id [{:keys [short rest]}]
  [:span.cid [:b short] [:span.rest rest]])

(defn- thread-link [t]
  [:a.jj-th {:replicant/key t :href (str "#" t)
             :on {:click (fn [e] (.preventDefault e) (.stopPropagation e) (app/go! (str "#" t)))}} t])

(defn- marks [{:keys [bookmarks remote tags threads wc conflict divergent immutable empty current]} & [detail?]]
  (list
   (for [{:keys [name conflict synced]} bookmarks]
     [:span.jj-bm {:replicant/key (str "b" name) :class [(when conflict "bad") (when-not synced "ahead")]}
      (str name (when conflict "??") (when-not synced "*"))])
   (for [{:keys [name remote]} remote :when (not= "git" remote)]
     [:span.jj-bm.remote {:replicant/key (str "r" name "@" remote)} (str name "@" remote)])
   (for [t tags] [:span.jj-bm.tag {:replicant/key (str "t" t)} t])
   (map thread-link threads)
   (for [w wc :when (and (not= "default" w) (not (re-matches #"T\d+-.*" w)))] [:span.jj-ws {:replicant/key (str "w" w)} (str w "@")])
   (when current [:span.jj-flag.wc "@"])
   (when conflict [:span.jj-flag.bad "conflict"])
   (when divergent [:span.jj-flag.bad "divergent"])
   (when empty [:span.jj-flag "empty"])
   ;; The log's graph draws an immutable change as ◆ already.
   (when (and detail? immutable) [:span.jj-flag "immutable"])))

(defn- pick! [commit]
  (let [{:keys [pick]} (jj)]
    (put! :pick nil)
    (plan! (str "Rebase " (:label pick) " onto " (subs commit 0 8)) (assoc (:action pick) :onto commit))))

(def root-commit (apply str (repeat 40 "0")))

(defn- node-view [{:keys [graph graph2 commit title author time current] :as row} picking]
  (let [root? (= root-commit commit)]
    [:div.jrow {:replicant/key commit :role "button" :tabindex 0
                :class [(when current "cur") (when picking "picking")]
                :on {:click (fn [_] (if picking (pick! commit) (app/go! (str "#jj/c/" commit))))}}
     [:div.jl [:span.gr graph] (short-id row) (marks row)
      (when-not root? [:span.jj-who author " · " (app/age-text time)])]
     [:div.jl [:span.gr (or graph2 (str/replace graph #"." " "))]
      [:span.jt {:class (when (str/blank? title) "none")}
       (cond root? "root()" (str/blank? title) "(no description)" :else title)]]]))

(defn- log-view [{:keys [log loading pick error revset]}]
  [:main.jj-log
   (when pick
     [:div.jj-pick [:span "Tap the destination for " [:b (:label pick)]]
      [:button {:type "button" :on {:click #(put! :pick nil)}} "Cancel"]])
   (when error [:p.jj-refused error])
   (cond (nil? log) [:p.empty "Loading"]
         (empty? (:rows log)) [:p.empty "No changes"])
   (map-indexed (fn [i row]
                  (if (:commit row)
                    (node-view row pick)
                    [:div.jl.go {:replicant/key (str "g" i)} [:span.gr (:graph row)]]))
                (:rows log))
   (when (:more log)
     [:button.earlier {:type "button" :disabled loading :on {:click #(sync-log! true)}} (if loading "Loading" "Load more")])])

(defn- repo-picker [{:keys [repos]}]
  (when (< 1 (count repos))
    [:select.jj-repo {:aria-label "Repository"
                      :value (repo)
                      :on {:change (fn [e]
                                     (let [v (.. e -target -value)]
                                       (.setItem js/localStorage "jj-repo" v)
                                       (swap! app/state update :jj assoc :repo v :log nil :changes {} :diffs {} :ops nil)
                                       (sync-log!)))}}
     (for [{:keys [name]} repos] [:option {:replicant/key name :value name} name])]))

(defn- revset-form [{:keys [revset]}]
  [:form.jj-revset {:on {:submit (fn [e] (.preventDefault e)
                                   (put! :revset (str/trim (.-value (.querySelector (.-target e) "input"))) :log nil)
                                   (sync-log!))}}
   [:input.txt {:type "search" :placeholder "Revset (jj's default)" :aria-label "Revset"
                :autocapitalize "off" :autocorrect "off" :spellcheck false :enterkeyhint "search"
                :replicant/on-mount (fn [{:replicant/keys [node]}] (set! (.-value node) (or revset "")))}]])

(defn- masthead [back-label back-hash title & more]
  (into [:header.masthead
         [:button.back {:type "button" :on {:click #(app/back! back-hash)}} back-label]
         [:h1 title]]
        more))

;; A change

(def langs
  {"clj" "clojure" "cljs" "clojure" "cljc" "clojure" "edn" "clojure" "snabb" "clojure" "scm" "scheme"
   "el" "emacs-lisp" "js" "javascript" "mjs" "javascript" "ts" "typescript" "tsx" "tsx" "py" "python"
   "md" "markdown" "sh" "bash" "fish" "fish" "json" "json" "css" "css" "html" "html" "zig" "zig"
   "c" "c" "h" "c" "rs" "rust" "go" "go" "toml" "toml" "yml" "yaml" "yaml" "yaml" "qnt" "typescript"
   "java" "java" "kbd" "lisp" "lua" "lua" "nix" "nix" "sql" "sql" "org" "org"})

(defn- lang-of [path]
  (or (get langs (last (str/split (str/lower-case path) #"\.")))
      (when (str/ends-with? path "Makefile") "make")))

(defn- parse-diff
  "The lines of git diff TEXT after its file header, each [kind text]."
  [text]
  (let [lines (str/split-lines text)
        body (drop-while #(not (str/starts-with? % "@@")) lines)]
    (if (and (empty? body) (seq lines))
      (mapv (fn [l] [:meta l]) (remove #(str/starts-with? % "diff --git") lines))
      (mapv (fn [l] (case (first l)
                      "@" [:hunk l]
                      "+" [:add (subs l 1)]
                      "-" [:del (subs l 1)]
                      " " [:ctx (subs l 1)]
                      [:meta l]))
            body))))

(defn- tokens-of [code lang]
  (when-let [f (.-highlightCode js/window)]
    (when-let [t (f code lang)] (js->clj t :keywordize-keys true))))

(defn- highlight-sides
  "LINES with each code line's tokens, from highlighting the old side and the
  new side as whole files would be, so a token can span lines."
  [lines lang]
  (let [side (fn [kinds] (keep-indexed (fn [i [k t]] (when (kinds k) [i t])) lines))
        tok (fn [pairs] (let [toks (tokens-of (str/join "\n" (map second pairs)) lang)]
                          (when toks (zipmap (map first pairs) toks))))
        new-side (side #{:ctx :add})
        old-side (side #{:del})
        a (tok new-side)
        b (tok old-side)]
    (mapv (fn [i [k t]] [k t (or (get a i) (get b i))]) (range) lines)))

(def ^:private highlighted (memoize (fn [text lang _] (highlight-sides (parse-diff text) lang))))

(defn- token [{:keys [content color italic]}]
  [:span {:style (cond-> {:color color} italic (assoc :font-style "italic"))} content])

(defn- diff-lines [path {:keys [text done]} all?]
  (let [lang (lang-of path)
        lines (if (and done lang (< (count text) highlight-max))
                (highlighted text lang (boolean (.-highlightCode js/window)))
                (mapv (fn [[k t]] [k t nil]) (parse-diff text)))
        n (count lines)]
    (list
     [:pre.jj-diff
      (map-indexed (fn [i [k t toks]]
                     [:span.dl {:replicant/key i :class (name k)}
                      [:span.sg (case k :add "+" :del "-" :ctx " " "")]
                      (if toks (map token toks) t)])
                   (if all? lines (take shown-lines lines)))]
     (when (and (not all?) (> n shown-lines))
       [:button.earlier {:type "button" :on {:click #(put! :all-lines path)}} (str "Show all " n " lines")])
     (when-not done [:p.jj-note "Loading…"]))))

(defn- file-view [commit all-lines diffs {:keys [path display status added removed]} conflicted]
  (let [d (get diffs (diff-key commit path))]
    [:details.jj-file {:replicant/key path
                       :on {:toggle (fn [e] (when (.. e -target -open) (load-diff! commit path)))}}
     [:summary
      [:span.st {:class status} (case status "added" "A" "removed" "D" "renamed" "R" "copied" "C" "M")]
      [:span.fp display]
      (when (conflicted path) [:span.jj-flag.bad "conflict"])
      [:span.n [:span.add (str "+" added)] " " [:span.del (str "−" removed)]]]
     (cond (nil? d) nil
           (:error d) [:p.jj-refused (:error d)]
           :else (diff-lines path d (= all-lines path)))]))

(defn- known-bookmarks [{:keys [log]}]
  (sort (distinct (for [r (:rows log) b (:bookmarks r)] (:name b)))))

(defn- describe-sheet [{:keys [commit description short]}]
  [:div.jj-sheet {:role "dialog" :aria-label "Describe"}
   [:form.jj-card {:on {:submit (fn [e]
                                  (.preventDefault e)
                                  (let [text (.-value (.querySelector (.-target e) "textarea"))]
                                    (plan! (str "Describe " short) {:op "describe" :rev commit :message text})))}}
    [:h2 (str "Describe " short)]
    [:textarea.jj-text {:rows 8 :aria-label "Description"
                        :replicant/on-mount (fn [{:replicant/keys [node]}] (set! (.-value node) (str/trimr (str description))))}]
    [:div.jj-btns
     [:button.jj-cancel {:type "button" :on {:click #(put! :sheet nil)}} "Cancel"]
     [:button.send {:type "submit"} "Review"]]]])

(defn- bookmark-sheet [{:keys [commit short]} names]
  [:div.jj-sheet {:role "dialog" :aria-label "Bookmark"}
   [:form.jj-card {:on {:submit (fn [e] (.preventDefault e))}}
    [:h2 (str "Bookmark at " short)]
    [:input.txt {:list "jj-bookmarks" :placeholder "Name" :aria-label "Bookmark name"
                 :autocapitalize "off" :autocorrect "off" :spellcheck false}]
    [:datalist#jj-bookmarks (for [n names] [:option {:replicant/key n :value n}])]
    [:div.jj-btns
     [:button.jj-cancel {:type "button" :on {:click #(put! :sheet nil)}} "Cancel"]
     (for [[op label] [["bookmark-set" "Set"] ["bookmark-move" "Move here"]]]
       [:button.send {:replicant/key op :type "button"
                      :on {:click (fn [e]
                                    (let [n (str/trim (.-value (.querySelector (.closest (.-target e) "form") "input")))]
                                      (when (seq n) (plan! (str label " " n " at " short) {:op op :rev commit :name n}))))}}
        label])]]])

(defn- rebase-sheet [{:keys [commit short]}]
  [:div.jj-sheet {:role "dialog" :aria-label "Rebase"}
   [:div.jj-card
    [:h2 (str "Rebase " short)]
    [:p.jj-note "Pick what moves, then tap the destination in the log."]
    (for [[mode label] [["revision" "This change only (-r)"] ["source" "It and its descendants (-s)"] ["branch" "Its whole branch (-b)"]]]
      [:button.opt {:replicant/key mode :type "button"
                    :on {:click (fn [] (put! :sheet nil
                                             :pick {:label (str short " (" ({"revision" "-r" "source" "-s" "branch" "-b"} mode) ")")
                                                    :action {:op "rebase" :mode mode :rev commit}})
                                  (app/back! "#jj"))}}
       label])
    [:div.jj-btns [:button.jj-cancel {:type "button" :on {:click #(put! :sheet nil)}} "Cancel"]]]])

(defn- change-actions [{:keys [commit short bookmarks immutable]}]
  (let [act (fn [label title action] [:button {:replicant/key label :type "button" :on {:click #(plan! title action)}} label])]
    [:div.acts.jj-acts
     (when-not immutable [:button {:type "button" :on {:click #(put! :sheet {:kind :describe})}} "Describe"])
     (act "New" (str "New change on " short) {:op "new" :rev commit})
     (when-not immutable (act "Edit" (str "Edit " short) {:op "edit" :rev commit}))
     (when-not immutable (act "Squash" (str "Squash " short " into its parent, keeping the parent's description") {:op "squash" :rev commit}))
     (when-not immutable (act "Abandon" (str "Abandon " short) {:op "abandon" :rev commit}))
     (when-not immutable [:button {:type "button" :on {:click #(put! :sheet {:kind :rebase})}} "Rebase…"])
     [:button {:type "button" :on {:click #(put! :sheet {:kind :bookmark})}} "Bookmark…"]
     (for [{:keys [name]} bookmarks]
       (act (str "Push " name) (str "Push " name " to its remote") {:op "push" :name name}))]))

(defn- change-view [{:keys [changes diffs all-lines] :as j} commit]
  (let [c (get changes commit)
        row (some #(when (= commit (:commit %)) %) (get-in j [:log :rows]))
        c* (merge row c)
        short (str (:short c*) (:rest c*))]
    (list
     (masthead "‹ Log" "#jj" (if (seq short) short (subs commit 0 8)))
     [:main.jj-change
      (cond (nil? c) [:p.empty (or (:error j) "Loading")]
            :else
            (list
             [:div.jj-marks (marks c* true)]
             [:pre.jj-desc {:class (when (str/blank? (:description c)) "none")}
              (if (str/blank? (:description c)) "(no description)" (:description c))]
             [:p.meta (:author c) " <" (:email c) "> · " (app/age-text (:time c))]
             [:p.meta.mono "commit " (:commit c)]
             (for [p (:parents c)]
               [:p.meta.mono {:replicant/key p} "parent "
                [:a {:href (str "#jj/c/" p) :on {:click (fn [e] (.preventDefault e) (app/go! (str "#jj/c/" p)))}} (subs p 0 12)]])
             (when (seq (remove #{"default"} (:wc c)))
               [:p.meta "Working copy of " (str/join ", " (map #(str % "@") (:wc c)))])
             (change-actions (assoc c* :short short))
             [:h2.jj-h (let [n (count (:files c))] (str n (if (= 1 n) " file" " files")))]
             (let [conflicted (set (:conflicted c))]
               (map #(file-view commit all-lines diffs % conflicted) (:files c)))))])))

;; The op log

(defn- ops-view [{:keys [ops]}]
  (list
   (masthead "‹ Log" "#jj" "Operations")
   [:main.jj-ops
    [:div.acts.jj-acts
     [:button {:type "button" :on {:click #(plan! "Undo the last operation" {:op "undo"})}} "Undo last"]]
    (cond (nil? ops) [:p.empty "Loading"]
          :else (for [{:keys [id short description workspace thread args time snapshot]} ops]
                  [:div.jj-op {:replicant/key id :class (when snapshot "snap")}
                   [:div.jl [:span.cid [:b short]] (if thread (thread-link thread) [:span.jj-ws (str workspace "@")])
                    [:span.jj-who (app/age-text time)]]
                   [:div.jt description]
                   (when args [:div.mono.jj-args args])]))]))

;; The tab

(defn- sub-route [s]
  (let [r (str (second (:view s)))]
    (cond (str/starts-with? r "/c/") [:change (subs r 3)]
          (= r "/ops") [:ops]
          :else [:log])))

(defn view [s]
  (let [j (:jj s)
        [kind arg] (sub-route s)
        c (when (= :change kind)
            (merge (some #(when (= arg (:commit %)) %) (get-in j [:log :rows])) (get-in j [:changes arg])))
        sheet (:sheet j)]
    [:div.shell.jj
     (case kind
       :change (change-view j arg)
       :ops (ops-view j)
       (list
        (masthead "‹ Inbox" "#inbox" "jj"
                  (repo-picker j)
                  [:a.link {:href "#jj/ops" :on {:click (fn [e] (.preventDefault e) (app/go! "#jj/ops"))}} "Ops"])
        (revset-form j)
        (log-view j)))
     (case (:kind sheet)
       :describe (describe-sheet (assoc c :short (str (:short c) (:rest c))))
       :bookmark (bookmark-sheet (assoc c :short (str (:short c) (:rest c))) (known-bookmarks j))
       :rebase (rebase-sheet (assoc c :short (str (:short c) (:rest c))))
       nil)
     (when (and sheet (nil? (:kind sheet))) (sheet-view sheet))
     (when-let [t (:toast j)] [:div.toast [:span t]])]))

(defn route!
  "Fetch what the jj view R (after #jj) shows."
  [r]
  (let [s @app/state
        [kind arg] (sub-route (assoc s :view [:jj r]))]
    (when-not (#{:describe :bookmark :rebase} (get-in s [:jj :sheet :kind]))
      (put! :sheet nil))
    (when (nil? (:repos (jj))) (sync-repos!))
    (case kind
      :change (sync-change! arg)
      :ops (sync-ops!)
      (when (:repos (jj)) (sync-log!)))))

(defonce ticking
  (js/setInterval (fn []
                    (let [s @app/state]
                      (when (and (= :jj (first (:view s))) (= [:log] (sub-route s))
                                 (not (.-hidden js/document)) (not (:sheet (:jj s))) (not (:pick (:jj s)))
                                 (not (:loading (:jj s))) (:repos (:jj s)))
                        (sync-log!))))
                  refresh-ms))

(swap! app/lazy assoc :jj {:view view :route! route!})
(route! (second (:view @app/state)))
