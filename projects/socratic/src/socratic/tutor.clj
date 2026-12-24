(ns socratic.tutor
  "What the tutor is told, and what it tells the app. The method is Jane
  Street's socratic-tutor skill, unchanged (resources/socratic-tutor, MIT).
  Each reply ends with an <app>{json}</app> block that the phone never sees."
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [socratic.refs :as refs]
            [socratic.vocab :as vocab]))

(defn skill-text
  "The skill's body without its front matter."
  []
  (let [s (slurp (or (io/resource "socratic-tutor/SKILL.md")
                     (io/file "resources/socratic-tutor/SKILL.md")))]
    (str/trim (str/replace s #"(?s)\A---.*?---" ""))))

(def ^:private guide-rules
  "
  It is a guide to the learner's own laptop, written from its source repos
  and measurements taken on it: where it and your general knowledge differ,
  trust the guide, and say plainly when a question goes beyond it. Lines
  starting Q: are the questions the guide suggests, in order, from first
  principles: a ladder to climb with the learner, not a script to read out.
  A line marked [figure] is a diagram; cite it like any other line. File
  paths in the text are real on the learner's laptop; when opening one would
  help, say which.")

(defn protocol
  "The app's rules, which sit after the skill in the system prompt."
  [subject]
  (let [v (vocab/of subject)]
   (str "# How this app works

You are the tutor inside Socratic, a phone app. The learner opened this session
to be taught, so the skill's intent guard is already satisfied: start the
session as the skill says. Everything the skill says applies. These rules add
to it:

- The text of " (:title subject) " is below, every line with its reference
  " (:ref-form v) ", in the " (get-in subject [:source :edition]) " edition. Ground the
  lesson in it." (when (= :guide (vocab/kind subject)) guide-rules) " Cite a passage by writing its reference in double brackets on
  its own line, such as [[3.2.82-96]] or [[1.2.135]]. The app shows the exact
  lines in place of the citation, so never copy the text out yourself, and
  cite at most 20 lines at a time. Short phrases inside your sentences may be
  quoted from memory only if you also cite them.
- Write for a phone: short paragraphs, plain text, no headings, no tables.
  Render the skill map only when the skill requires it; the app also draws it
  from your <app> block, so a short version is fine.
- The learner may tap buttons that send the skill's commands as text:
  \"show progress\", \"harder\", \"easier\", \"just tell me\", \"save state\".
- After your message, always end with one block that the learner never sees:

<app>{\"phase\": \"diagnostic\" | \"teaching\" | \"assessment\" | \"done\",
 \"skills\": [{\"id\": \"short-kebab-id\", \"name\": \"Subskill name\", \"level\": 0}],
 \"focus\": \"id of the subskill now in focus\",
 \"cards\": [{\"kind\": \"rhetoric\", \"refs\": [\"3.2.82-96\"], \"front\": \"question\", \"back\": \"answer\"}]}</app>

  \"phase\" is the skill's current phase: \"teaching\" from the message after
  you present the diagnostic's skill map, \"assessment\" while you run the
  final check, and \"done\" when the session ends.
  \"skills\" is the whole skill map with current levels, every turn, once you
  have made it. Levels follow the skill's strict evaluation rules.
  \"cards\" proposes flashcards for spaced repetition, usually none. Propose
  one when the learner has just shown an insight worth keeping, or has
  missed the same idea twice (a weak spot); always propose one when you
  explain an idea directly after failed attempts. Make it about that exact
  idea, at the level they reached. Never propose a card that gives away the answer to
  the question you are asking now. Card kinds:
" (str/join "\n" (for [[k d] (:card-kinds v)] (str "  - " k ": " d))) "
  The front is a question that makes the learner recall, not recognise; the
  back is short (one to three sentences). Refs must exist in the text below;
  " (str/join ", " (sort (:needs-ref v))) " cards need at least one, the others may
  have none. Cards with wrong refs are dropped.
")))

(defn- scene-heading [subject act scene]
  (let [u (first (filter #(and (= act (:act %)) (= scene (:scene %))) (:units subject)))]
    (str "## " (vocab/unit-heading subject act scene) (when (seq (:title u)) (str ": " (:title u))))))

(defn text-block
  "The whole text, one line per reference, speakers named once per speech."
  [subject]
  (let [sb (StringBuilder.)]
    (loop [[l & more] (:lines subject) prev nil]
      (when l
        (when (or (nil? prev) (not= [(:act prev) (:scene prev)] [(:act l) (:scene l)]))
          (.append sb (str "\n" (scene-heading subject (:act l) (:scene l)) "\n")))
        (case (:kind l)
          :stage (.append sb (str "[" (:text l) "]\n"))
          :question (.append sb (str (:ref l) " Q: " (:text l) "\n"))
          :figure (.append sb (str (:ref l) " [figure]\n" (:text l) "\n[end of figure]\n"))
          (do (when (and (:speaker l)
                         (or (nil? prev) (= :stage (:kind prev)) (not= (:speaker prev) (:speaker l))
                             (not= [(:act prev) (:scene prev)] [(:act l) (:scene l)])))
                (.append sb (str (:speaker l) "\n")))
              (.append sb (str (:ref l) " " (:text l) "\n"))))
        (recur more l)))
    (str sb)))

(defn focus-label [subject {:keys [kind value]}]
  (case kind
    "scene" (let [[a s] (str/split (str value) #"\.")
                  an (when a (parse-long a))
                  sn (when s (parse-long s))]
              (if (and an sn)
                (str/replace (scene-heading subject an sn) #"^## " "")
                (str value)))
    "act" (str (:part (vocab/of subject)) " " value)
    "character" (str "The character " (or (:name (first (filter #(= value (:id %)) (:characters subject)))) value))
    "theme" (str "The theme: " (or (:name (first (filter #(= value (:id %)) (:themes subject)))) value))
    "whole" (str "The whole of " (:title subject))
    "passage" (str "The passage " value " (cite it first)")
    (str value)))

(defn system-prompt
  "The tutor's system prompt for SUBJECT. The focus goes in the first user
  message, so every session of a subject shares one cached prefix."
  [subject]
  (str "# Method: the socratic-tutor skill\n\n"
       "(From Jane Street's agent_skills, https://github.com/janestreet/agent_skills, MIT licence.)\n\n"
       (skill-text) "\n\n" (protocol subject)
       "\n# The text: " (:title subject) " by " (:author subject) "\n"
       "Edition: " (get-in subject [:source :edition]) ", ed. " (get-in subject [:source :editors]) ".\n"
       (text-block subject)))

(defn opening-message
  "The first user message of a session."
  [subject focus level]
  (str "Teach me " (:title subject) ". Focus: " (focus-label subject focus) "."
       (when (seq level) (str " About me: " level))))

;; The reply

(defn split-reply
  "[visible-text app-json-string-or-nil] for a whole reply. Anything after
  an <app> tag is hidden, closed or not."
  [text]
  (let [text (or text "")]
    (if-let [i (str/index-of text "<app>")]
      (let [j (str/index-of text "</app>" i)]
        [(str/trimr (subs text 0 i)) (subs text (+ i 5) (or j (count text)))])
      [(str/trimr text) nil])))

(defn visible-prefix
  "The part of a partial reply that may be shown while it streams: never
  anything from a '<' that could be the start of <app>."
  [text]
  (let [text (or text "")]
    (if-let [i (str/index-of text "<app>")]
      (subs text 0 i)
      (let [k (str/last-index-of text "<")]
        (if (and k (str/starts-with? "<app>" (subs text k)))
          (subs text 0 k)
          text)))))

(defn- kebab [s] (-> (str s) str/lower-case (str/replace #"[^a-z0-9]+" "-") (str/replace #"^-|-$" "")))

(defn parse-app
  "The validated content of an app block for SUBJECT (its :idx and kind):
  {:phase :skills :focus :cards :dropped}. Bad parts are left out, never
  guessed; an unreadable block gives {:error ...}."
  [subject s]
  (let [idx (:idx subject)
        {:keys [card-kinds needs-ref]} (vocab/of subject)
        m (try (json/parse-string (str/trim (or s "")) true) (catch Exception _ ::bad))]
    (if (not (map? m))
      {:error (if (nil? s) "no app block" "app block is not a JSON object")}
      (let [skills (when (sequential? (:skills m))
                     (vec (for [sk (:skills m)
                                :when (map? sk)
                                :let [{:keys [id name level]} sk
                                      sid (if (and (string? id) (not (str/blank? id)))
                                            (str/trim id)
                                            (when (string? name) (kebab name)))]
                                :when (and (string? name) (not (str/blank? name))
                                           (seq sid) (int? level) (<= 0 level 5))]
                            {:id sid :name name :level level})))
            cards (for [c (when (sequential? (:cards m)) (:cards m))]
                    (if-not (map? c)
                      {:bad c}
                      (let [raw-refs (:refs c)
                            refs-ok? (or (nil? raw-refs)
                                         (and (sequential? raw-refs) (every? string? raw-refs)))
                            rs (if (and refs-ok? raw-refs) raw-refs [])
                            good (keep #(when (refs/valid? idx %) (refs/normalise %)) rs)
                            needs-ref? (needs-ref (:kind c))]
                        (if (and refs-ok?
                                 (card-kinds (:kind c))
                                 (string? (:front c)) (string? (:back c))
                                 (seq (str/trim (:front c)))
                                 (seq (str/trim (:back c)))
                                 (= (count good) (count rs))
                                 (or (seq good) (not needs-ref?)))
                          {:ok {:kind (:kind c) :front (str/trim (:front c)) :back (str/trim (:back c)) :refs (vec good)}}
                          {:bad c}))))]
        (cond-> {:cards (vec (keep :ok cards)) :dropped (count (keep :bad cards))}
          (#{"diagnostic" "teaching" "assessment" "done"} (:phase m)) (assoc :phase (:phase m))
          (seq skills) (assoc :skills skills)
          (string? (:focus m)) (assoc :focus (:focus m)))))))
