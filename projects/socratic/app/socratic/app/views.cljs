(ns socratic.app.views
  "Pure views: (app state now) returns hiccup for Replicant. Event handlers
  are action vectors, which socratic.app.core performs."
  (:require [clojure.string :as str]
            [socratic.app.fsrs :as fsrs]
            [socratic.deck :as deck]
            [socratic.refs :as refs]
            [socratic.vocab :as vocab]))

;; Text and passages

(defn line-view
  "One line of a text: a stage direction, or a numbered line (prose, verse,
  a question, a figure), with its speaker when it starts a speech. ATTRS go
  on the numbered line."
  [l prev attrs]
  (if (= :stage (:kind l))
    [:div.stage {:replicant/key (:ref l)} (:text l)]
    [:div {:replicant/key (:ref l)}
     (when (and (:speaker l) (or (nil? prev) (= :stage (:kind prev)) (not= (:speaker prev) (:speaker l))))
       [:div.speaker (:speaker l)])
     [:div.line (merge-with #(str %1 " " %2) {:class (name (or (:kind l) :verse))} attrs)
      [:span.ln (str (:n l))]
      (if (= :figure (:kind l)) [:pre.lt (:text l)] [:span.lt (:text l)])]]))

(defn passage-view
  "The lines of RANGE from the subject's own text, with references."
  [idx range]
  (if-let [ls (and idx (refs/passage idx range))]
    [:figure.passage {:replicant/key range}
     [:figcaption (refs/normalise range)]
     (for [[i l] (map-indexed vector ls)]
       (line-view l (when (pos? i) (nth ls (dec i))) nil))]
    [:figure.passage.missing [:figcaption range] [:div.dim "(not in the text)"]]))

(defn- emph [s]
  (let [tokens (re-seq #"\*\*[^*]+\*\*|\*[^*\s][^*]*\*|[^*]+|\*" s)]
    (for [t tokens]
      (cond (and (str/starts-with? t "**") (str/ends-with? t "**") (> (count t) 4)) [:strong (subs t 2 (- (count t) 2))]
            (and (str/starts-with? t "*") (str/ends-with? t "*") (> (count t) 2)) [:em (subs t 1 (dec (count t)))]
            :else t))))

(defn rich-text
  "Tutor text: paragraphs, with each [[ref]] citation drawn as its passage."
  [idx text]
  (into [:div.rich]
        (mapcat (fn [i part]
                  (if (odd? i)
                    [(passage-view idx part)]
                    (for [p (str/split (str/trim part) #"\n\s*\n") :when (seq (str/trim p))]
                      (if (re-find #"[█░]" p)
                        [:pre.map p]
                        [:p (interpose [:br] (map emph (str/split-lines p)))]))))
                (range) (refs/split-citations text))))

;; Pieces

(defn- bar [level]
  [:span.bar (for [i (range 5)] [:span {:class (if (< i level) "on" "off")}])])

(defn skill-map [skills]
  (when (seq skills)
    (let [total (reduce + (map :level skills))
          pct (js/Math.round (* 100 (/ total (* 5 (count skills)))))]
      [:div.skills
       [:div.skills-head [:span "Skill map"] [:span.dim (str pct "%")]]
       (for [{:keys [id name level]} skills]
         [:div.skill {:replicant/key id} [:span.sname name] (bar level) [:span.lvl (str level "/5")]])])))

(defn- nav [st due]
  (let [page ({:session :tutor} (first (:route st)) (first (:route st)))
        item (fn [k href label] [:a {:href href :class (when (= page k) "on")} label])]
    [:nav.tabs
     (item :home "#/" "Home")
     (item :tutor "#/tutor" "Tutor")
     (item :review "#/review" (str "Review" (when (pos? due) (str " " due))))
     (item :cards "#/cards" "Cards")
     (item :progress "#/progress" "Progress")]))

(defn- subject-of [st] (first (filter #(= (:subject st) (:id %)) (:subjects st))))
(defn- idx-of [st] (get-in st [:texts (:subject st)]))

;; Pages

(defn starter-missing
  "The subject's starter cards that are not in the deck yet (deleted ones
  count as in it, so a removed card stays removed)."
  [st s]
  (remove #(contains? (:cards st) (:id %)) (:cards s)))

(defn home [st now due]
  (let [s (subject-of st)
        v (vocab/of s)
        c (deck/counts (assoc st :cards (into {} (filter #(= (:id s) (:subject (val %)))) (:cards st))))
        others (remove #(= (:id %) (:id s)) (:subjects st))
        starter (when s (starter-missing st s))]
    [:main
     [:h1 (or (:title s) "Socratic")]
     (when s [:p.byline (str (:author s) " · " (get-in s [:source :edition]))])
     (when (seq others)
       [:div.seg.subjects
        (for [x (sort-by :title (:subjects st))]
          [:button {:replicant/key (:id x) :class (when (= (:id x) (:id s)) "on")
                    :on {:click [:subject (:id x)]}} (:title x)])])
     [:div.big-actions
      [:a.big {:href "#/review"} [:strong (str due)] [:span (if (= 1 due) "card to review" "cards to review")]]
      [:a.big {:href "#/tutor"} [:strong "Tutor"] [:span "a Socratic session"]]]
     [:p.dim (str (:new c) " new · " (:learning c) " learning · " (:review c) " in review")]
     (when (seq starter)
       [:div.starter
        [:p (str (count starter) " starter cards come with " (:title s) ".")]
        [:button.primary {:on {:click [:add-starter]}} "Add them to my deck"]])
     (when-let [ss (seq (take 4 (:sessions st)))]
       [:section
        [:h2 "Recent sessions"]
        (for [x ss]
          [:a.row {:href (str "#/session/" (:id x)) :replicant/key (:id x)}
           [:span (:title x)] [:span.dim (:phase x)]])])
     [:section
      [:h2 "Also"]
      [:a.row {:href "#/read"} [:span (:read v)] [:span.dim "select lines to make a card"]]
      [:a.row {:href "#/about"} [:span "About and credits"] [:span.dim ""]]]
     (when-not (:online st) [:p.note "Offline: reviews are saved here and sent when you are back."])]))

(defn focus-kinds
  "[kind label] for the ways to focus a session in subject S."
  [s]
  (let [v (vocab/of s)]
    (cond-> [["scene" (:unit v)] ["act" (:part v)]]
      (:people v) (conj ["character" (:people v)])
      true (conj ["theme" "Theme"] ["whole" (:whole v)]))))

(defn focus-options
  "[value label] pairs for a focus KIND in subject S."
  [s kind]
  (case kind
    "scene" (for [u (:units s)] [(str (:act u) "." (:scene u)) (str (:act u) "." (:scene u) "  " (:title u))])
    "act" (for [a (distinct (map :act (:units s)))
                 :let [t (:title (first (filter #(= a (:n %)) (:parts s))))]]
             [(str a) (str (:part (vocab/of s)) " " a (when t (str ": " t)))])
    "character" (for [c (:characters s) :when (not (re-find #"\.|nonspeaking" (str (:id c) (:name c))))]
                  [(:id c) (str (:name c) (when (:desc c) (str ", " (:desc c))))])
    "theme" (for [t (:themes s)] [(:id t) (:name t)])
    "whole" [["all" (str "All of " (:title s))]]))

(defn tutor [st]
  (let [s (subject-of st)
        kind (or (:focus-kind st) "scene")
        options (focus-options s kind)
        value (or (get-in st [:focus-value kind]) (ffirst options))]
    [:main
     [:h1 "Tutor"]
     [:p "The tutor asks rather than tells. It starts with a few questions to place you, then works subskill by subskill."]
     [:div.seg (for [[k label] (focus-kinds s)]
                 [:button {:class (when (= k kind) "on") :on {:click [:set [:focus-kind] k]}} label])]
     [:select.pick {:on {:change [:input [:focus-value kind]]}}
      (for [[v label] options] [:option {:value v :selected (= v value)} label])]
     [:textarea.level {:placeholder "Optional: what you already know, or what you want from this session"
                       :value (or (:level st) "") :on {:input [:input [:level]]}}]
     [:button.primary {:on {:click [:start-tutor]}} "Start session"]
     (when (:error st) [:p.error (:error st)])
     (when-let [ss (seq (:sessions st))]
       [:section [:h2 "Sessions"]
        (for [x ss]
          [:a.row {:href (str "#/session/" (:id x)) :replicant/key (:id x)}
           [:span (:title x)]
           [:span.dim (let [sk (:skills x)] (if (seq sk) (str (js/Math.round (* 100 (/ (reduce + (map :level sk)) (* 5 (count sk))))) "%") (:phase x)))]])])]))

(def commands [["show progress" "Progress"] ["harder" "Harder"] ["easier" "Easier"] ["just tell me" "Just tell me"] ["save state" "Save state"]])

(defn session-page [st]
  (let [s (:session st)
        idx (idx-of st)]
    (if-not s
      [:main [:p.dim "Loading…"]]
      [:main.session
       [:h1.small (:title s)]
       [:p.dim (str "Phase: " (:phase s))]
       (when (seq (:skills s)) [:details.mapbox [:summary "Skill map"] (skill-map (:skills s))])
       [:div.chat
        (for [m (:messages s) :when (not (and (= "user" (:role m)) (str/starts-with? (:text m) "Teach me ")))]
          [:div {:replicant/key (:id m) :class (str "msg " (:role m))}
           (if (= "assistant" (:role m)) (rich-text idx (:text m)) [:p (:text m)])])
        (when-let [t (:streaming s)]
          [:div.msg.assistant.streaming (if (seq t) (rich-text idx t) [:p.dim "Thinking…"])])]
       (when-let [cs (seq (:new-cards s))]
         [:section.tray
          [:h2 (str (count cs) (if (= 1 (count cs)) " card" " cards") " added from this session")]
          (for [c cs]
            [:div.card-mini {:replicant/key (:id c)}
             [:div [:span.kind (:kind c)] " " (:front c)]
             [:div.mini-actions
              [:button {:on {:click [:edit-card (:id c)]}} "Edit"]
              [:button {:on {:click [:delete-card (:id c)]}} "Remove"]]])])
       (when (:error s) [:p.error (:error s)])
       [:div.commands (for [[cmd label] commands]
                        [:button {:on {:click [:command cmd]} :disabled (:busy s)} label])]
       [:form.composer {:on {:submit [:submit [:send]]}}
        [:textarea {:placeholder "Your answer" :value (or (:draft st) "") :rows 3
                    :on {:input [:input [:draft]]}}]
        [:button.primary {:type "submit" :disabled (boolean (:busy s))} (if (:busy s) "…" "Send")]]])))

(defn review [st now]
  (let [{:keys [card shown]} (:review st)
        c (get-in st [:cards card])
        mem (get-in st [:mem card])
        idx (get-in st [:texts (:subject c)])]
    (cond
      (nil? card)
      [:main [:h1 "Review"] [:p "Nothing is due. Come back later, or start a tutor session to make cards."]
       [:a.row {:href "#/tutor"} [:span "Start a session"] [:span.dim ""]]]

      (nil? mem) [:main [:p.dim "Loading…"]]

      :else
      [:main.review
       [:div.meta [:span.kind (:kind c)] [:span.dim ({0 "new" 1 "learning" 2 "review" 3 "relearning"} (:state mem))]]
       [:div.front (rich-text idx (:front c))]
       (if-not shown
         [:button.primary.reveal {:on {:click [:reveal]}} "Show answer"]
         [:div
          [:hr]
          [:div.back (rich-text idx (:back c))]
          (for [r (:refs c)] (passage-view idx r))
          (let [p (when-let [s (:sched st)] (fsrs/preview s mem now))]
            [:div.grades
             (for [[g label] [[1 "Again"] [2 "Hard"] [3 "Good"] [4 "Easy"]]]
               [:button {:class (str "g" g) :on {:click [:grade g]}}
                [:span label] [:span.ivl (when p (fsrs/interval-label now (get p g)))]])])])])))

(defn cards-page [st]
  (let [q (str/lower-case (or (:card-query st) ""))
        cs (->> (vals (:cards st))
                (filter #(and (= (:subject st) (:subject %)) (not (:deleted %))))
                (filter #(or (str/blank? q) (str/includes? (str/lower-case (str (:front %) " " (:back %) " " (:kind %))) q)))
                (sort-by :created-at >))]
    [:main
     [:h1 "Cards"]
     [:div.toolbar
      [:input {:type "search" :placeholder "Search" :value (or (:card-query st) "") :on {:input [:input [:card-query]]}}]
      [:button.primary {:on {:click [:new-card {}]}} "Add"]]
     [:p.dim (str (count cs) " cards")]
     (for [c (take 200 cs)
           :let [m (get-in st [:mem (:id c)])]]
       [:a.card-row {:replicant/key (:id c) :on {:click [:edit-card (:id c)]}}
        [:div [:span.kind (:kind c)] (when (:suspended c) [:span.kind "suspended"]) " " (:front c)]
        [:div.dim (str (str/join ", " (:refs c))
                       (when m (str "  · " ({0 "new" 1 "learning" 2 "review" 3 "relearning"} (:state m))
                                    (when (pos? (:reps m)) (str ", " (:reps m) " reviews")))))]])]))

(defn card-editor [st]
  (let [c (:editing st)
        idx (get-in st [:texts (:subject c)])
        refs-text (or (:refs-text st) (str/join ", " (:refs c)))
        rs (remove str/blank? (map str/trim (str/split refs-text #",")))
        bad (remove #(refs/valid? idx %) rs)]
    (if-not c
      [:main [:p.dim "No card."] [:a {:href "#/cards"} "Back to cards"]]
      [:main
       [:h1 (if (:new c) "New card" "Edit card")]
       [:label "Kind"]
       [:select {:on {:change [:input [:editing :kind]]}}
        (for [k (cons "manual" (keys (:card-kinds (vocab/of (first (filter #(= (:subject c) (:id %)) (:subjects st)))))))]
          [:option {:value k :selected (= k (:kind c))} k])]
       [:label "Front (the question)"]
       [:textarea {:value (:front c) :rows 3 :on {:input [:input [:editing :front]]}}]
       [:label "Back (the answer)"]
       [:textarea {:value (:back c) :rows 3 :on {:input [:input [:editing :back]]}}]
       [:label "Passages, such as 3.2.82-96, separated by commas"]
       [:input {:value refs-text :on {:input [:input [:refs-text]]}}]
       (when (seq bad) [:p.error (str "Not in the text: " (str/join ", " bad))])
       (for [r rs :when (refs/valid? idx r)] (passage-view idx r))
       [:div.toolbar
        [:button.primary {:disabled (or (seq bad) (str/blank? (:front c)) (str/blank? (:back c)))
                          :on {:click [:save-card (-> c (dissoc :new) (assoc :refs (mapv refs/normalise rs)))]}} "Save"]
        (when-not (:new c)
          [:button {:on {:click [:save-card (assoc c :suspended (not (:suspended c)))]}} (if (:suspended c) "Unsuspend" "Suspend")])
        (when-not (:new c)
          [:button {:on {:click [:save-card (assoc c :deleted true)]}} "Delete"])]])))

(defn- bars-svg [values label-fn]
  (let [mx (max 1 (apply max values))
        n (count values)
        w (/ 340 n)]
    [:svg {:viewBox "0 0 360 120" :class "chart"}
     (for [[i v] (map-indexed vector values)
           :let [h (* 80 (/ v mx))]]
       [:g {:replicant/key i}
        [:rect {:x (+ 10 (* i w)) :y (- 100 h) :width (max 1 (- w 3)) :height h :fill "#33302e"}]
        (when (pos? v) [:text {:x (+ 10 (* i w) (/ (- w 3) 2)) :y (- 96 h) :text-anchor "middle" :font-size 11} (str v)])
        (when-let [l (label-fn i)] [:text {:x (+ 10 (* i w) (/ (- w 3) 2)) :y 116 :text-anchor "middle" :font-size 11 :fill "#66605c"} l])])]))

(defn progress [st now]
  (let [c (deck/counts st)
        off (- (.getTimezoneOffset (js/Date.)))
        fc (deck/forecast (assoc st :now now :offset-min off) 14)
        rpd (deck/reviews-per-day (assoc st :now now :offset-min off) 14)
        ret (deck/true-retention (assoc st :now now) 30)
        {:keys [settings params reviews min-reviews history]} (:server st)
        model (or (:model settings) "FSRS-7")]
    [:main
     [:h1 "Progress"]
     [:div.stats
      [:div [:strong (:new c)] [:span "new"]]
      [:div [:strong (:learning c)] [:span "learning"]]
      [:div [:strong (:review c)] [:span "in review"]]
      [:div [:strong (if (:rate ret) (str (js/Math.round (* 100 (:rate ret))) "%") "–")] [:span "recalled, 30 d"]]]
     [:h2 "Due in the next 14 days"]
     (bars-svg fc #(case % 0 "today" 7 "+7" 13 "+13" nil))
     [:h2 "Reviews in the last 14 days"]
     (bars-svg rpd #(case % 0 "-13" 13 "today" nil))
     [:h2 "Sessions"]
     (if-let [ss (seq (filter #(seq (:skills %)) (:sessions st)))]
       (for [x ss]
         [:div {:replicant/key (:id x)} [:a {:href (str "#/session/" (:id x))} (:title x)] (skill-map (:skills x))])
       [:p.dim "No skill maps yet."])
     [:h2 "Scheduler"]
     [:p (str model ", the reference ts-fsrs. "
              (if params
                (str "Fitted to your " (:reviews params) " reviews on " (.toLocaleDateString (js/Date. (:trained-at params)))
                     ": log loss " (.toFixed (:loss-before params) 4) " → " (.toFixed (:loss-after params) 4) ".")
                (str "Default parameters, until you have " (or min-reviews 400) " reviews; then they are fitted to you automatically. " (or reviews 0) " so far.")))]
     (when-let [r (:optimise-result st)] [:p.note (str (:note r))])
     [:div.seg
      (for [m ["FSRS-7" "FSRS-6"]]
        [:button {:class (when (= m model) "on") :on {:click [:settings {:model m}]}} m])]
     [:label (str "Target retention: " (js/Math.round (* 100 (or (:retention settings) 0.9))) "%")]
     [:div.seg
      (for [r [0.85 0.9 0.95]]
        [:button {:class (when (= r (:retention settings)) "on") :on {:click [:settings {:retention r}]}} (str (js/Math.round (* 100 r)) "%")])]
     [:button {:on {:click [:optimise]} :disabled (or (:optimising st) (< (or reviews 0) 2))}
      (if (:optimising st) "Fitting…" "Fit parameters now")]
     (when (seq history)
       [:details [:summary "Fitting history"]
        (for [h history]
          [:p.dim {:replicant/key (:trained-at h)}
           (str (.toLocaleDateString (js/Date. (:trained-at h))) " " (:model h) ", " (:reviews h) " reviews: "
                (:note h) (when (:loss-after h) (str " (" (.toFixed (:loss-before h) 4) " → " (.toFixed (:loss-after h) 4) ")")))])])]))

(defn read-page [st]
  (let [s (subject-of st)
        idx (idx-of st)
        scene (or (:read-scene st) "1.1")
        [a sc] (map js/parseInt (str/split scene #"\."))
        sel (:selection st)
        range (when sel (let [[f t] (sort-by #(get (:pos idx) %) [(:from sel) (:to sel)])] (if (= f t) f (str f "-" t))))]
    [:main.read
     [:h1 "Read"]
     [:select.pick {:on {:change [:input [:read-scene]]}}
      (for [u (:units s)] (let [v (str (:act u) "." (:scene u))]
                            [:option {:value v :selected (= v scene)} (str v "  " (:title u))]))]
     [:p.dim "Tap a line, then another, to select a passage."]
     (when range
       [:div.selbar
        [:span (refs/normalise range)]
        [:button {:on {:click [:new-card {:refs [(refs/normalise range)] :kind (:passage-card (vocab/of s))}]}} "Make card"]
        [:button {:on {:click [:start-session {:focus {:kind "passage" :value (refs/normalise range)}}]}} "Ask tutor"]
        [:button {:on {:click [:clear-selection]}} "Clear"]])
     [:div.text
      (when idx
        (let [ls (filter #(and (= a (:act %)) (= sc (:scene %))) (:lines idx))
              [i j] (when sel (sort [(get (:pos idx) (:from sel)) (get (:pos idx) (:to sel))]))]
          (for [[k l] (map-indexed vector ls)
                :let [prev (when (pos? k) (nth ls (dec k)))
                      p (get (:pos idx) (:ref l))
                      on? (and i (<= i p j))]]
            (line-view l prev {:class (when on? "sel") :on {:click [:select-line (:ref l)]}}))))]]))

(defn about [st]
  (let [s (subject-of st)]
    [:main.about
     [:h1 "About"]
     [:p "Socratic is a tutor that asks rather than tells, and a spaced-repetition deck that its sessions write for you."]
     [:h2 "The method"]
     [:p "The tutor follows Jane Street's socratic-tutor skill, unchanged: "
      [:a {:href "https://github.com/janestreet/agent_skills/blob/master/socratic-tutor/SKILL.md"} "janestreet/agent_skills"]
      ". MIT licence, copyright 2026 Jane Street Group, LLC."]
     [:h2 "The text"]
     (when s
       (if (= :guide (vocab/kind s))
         [:p (str (:title s) ": " (:author s) ", " (get-in s [:source :edition]) ", by "
                  (get-in s [:source :editors]) ". " (get-in s [:source :note]))]
         [:p (str (:title s) " by " (:author s) ", the " (get-in s [:source :edition]) " edition, edited by "
                  (get-in s [:source :editors]) ". " (get-in s [:source :publisher]) ", ")
          [:a {:href (get-in s [:source :url])} "folger.edu"]
          ". Licensed " [:a {:href (get-in s [:source :licence-url])} (get-in s [:source :licence])]
          ". " (get-in s [:source :note])]))
     [:h2 "Scheduling"]
     [:p "FSRS by the Open Spaced Repetition project: "
      [:a {:href "https://github.com/open-spaced-repetition/ts-fsrs"} "ts-fsrs"] " schedules on this device, and "
      [:a {:href "https://github.com/open-spaced-repetition/fsrs-rs"} "fsrs-rs"]
      " (through @open-spaced-repetition/binding) fits the parameters to your history. Both MIT."]
     [:h2 "The model"]
     [:p "The tutor is Claude, through Claude Code on your own subscription."]]))

(defn app [st now]
  (let [due (count (deck/queue {:cards (:cards st) :mem (:mem st) :logs-by-card (:logs-by-card st) :now now
                                :new-per-day 20 :offset-min (- (.getTimezoneOffset (js/Date.))) :subject (:subject st)}))
        [page] (:route st)]
    [:div.app
     (case page
       :home (home st now due)
       :tutor (tutor st)
       :session (session-page st)
       :review (review st now)
       :cards (cards-page st)
       :card (card-editor st)
       :progress (progress st now)
       :read (read-page st)
       :about (about st)
       (home st now due))
     (nav st due)]))
