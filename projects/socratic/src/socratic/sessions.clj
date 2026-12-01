(ns socratic.sessions
  "Tutor sessions: a focus in a subject, the conversation, the skill map, and
  the cards the tutor adds."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [socratic.claude :as claude]
            [socratic.db :as db]
            [socratic.refs :as refs]
            [socratic.subjects :as subjects]
            [socratic.tutor :as tutor]))

(defonce ^{:doc "The data directory, when set in-process (tests)."} data-override (atom nil))

(defn data-dir [] (str (fs/absolutize (or @data-override (System/getenv "SOCRATIC_DATA") "data"))))
(defn model [] (or (System/getenv "SOCRATIC_CLAUDE_MODEL") "sonnet"))

(defn- system-file
  "The subject's system prompt on disk, rewritten when it changes, so every
  session of a subject shares one cached prompt prefix."
  [subject]
  (let [f (fs/path (data-dir) "prompts" (str (:id subject) ".md"))
        text (tutor/system-prompt subject)]
    (fs/create-dirs (fs/parent f))
    (when-not (and (fs/exists? f) (= text (slurp (str f))))
      (spit (str f) text))
    (str f)))

(defn- claude-opts [session subject]
  {:model (model) :system-file (system-file subject) :session-id (:id session)
   :resume? (boolean (:claude-session session)) :dir (str (fs/path (data-dir) "claude"))})

(defn uuid [] (str (random-uuid)))

(defn create!
  "A new session; starts its Claude Code process so the first turn is warm."
  [{:keys [subject focus level]}]
  (let [s (subjects/subject subject)
        id (uuid)]
    (when-not s (throw (ex-info "no such subject" {:status 404})))
    (db/create-session! {:id id :subject subject :focus (assoc focus :level level)
                         :title (tutor/focus-label s focus)})
    (future (try (claude/ensure! id (claude-opts (db/session id) s)) (catch Exception _ nil)))
    (db/session id)))

(defn view [id]
  (when-let [s (db/session id)]
    (assoc s :messages (db/messages id))))

(defn- add-cards!
  "Store the tutor's cards for SESSION; returns them."
  [session message-id cards]
  (let [t (db/now)
        cs (vec (for [[i c] (map-indexed vector cards)]
                  (assoc c :id (str message-id "-" i) :subject (:subject session)
                         :origin {:session (:id session) :message message-id}
                         :created-at t :updated-at t :suspended false :deleted false)))]
    (when (seq cs) (db/apply-batch! {:cards cs :logs []}))
    cs))

(defn turn!
  "One exchange. TEXT nil opens the session. ON-TEXT gets the visible reply
  so far while it streams. Returns {:message :skills :phase :cards :dropped}
  or {:error}."
  [id text on-text]
  (let [session (db/session id)
        subject (subjects/subject (:subject session))
        opening? (empty? (db/messages id))
        prompt (if (and opening? (str/blank? text))
                 (tutor/opening-message subject (:focus session) (get-in session [:focus :level]))
                 text)]
    (when (str/blank? prompt) (throw (ex-info "empty message" {:status 400})))
    (db/add-message! {:id (uuid) :session id :role "user" :text prompt})
    (let [r (claude/turn! id (claude-opts session subject) prompt
                          (fn [so-far] (on-text (tutor/visible-prefix so-far))))]
      (if (:error r)
        r
        (let [[visible app-text] (tutor/split-reply (:text r))
              app (tutor/parse-app (:idx subject) app-text)
              mid (uuid)
              cards (add-cards! session mid (:cards app))]
          (db/add-message! {:id mid :session id :role "assistant" :text visible
                            :app (cond-> (dissoc app :cards) (seq cards) (assoc :cards (mapv :id cards)))})
          (db/update-session! id (cond-> {:claude-session id}
                                   (:phase app) (assoc :phase (:phase app))
                                   (:skills app) (assoc :skills (:skills app))))
          {:message {:id mid :role "assistant" :text visible
                     :refs (vec (filter #(refs/valid? (:idx subject) %) (refs/citations visible)))}
           :skills (:skills (db/session id)) :phase (:phase (db/session id))
           :cards cards :dropped (:dropped app) :app-error (:error app)})))))
