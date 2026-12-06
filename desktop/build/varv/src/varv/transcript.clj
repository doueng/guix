(ns varv.transcript
  "A conversation's append-only message log and its prompts."
  (:require [babashka.fs :as fs]
            [varv.conversation :as conversation]
            [cheshire.core :as json]
            [clojure.string :as str]))

(defn- messages-file [dir] (conversation/file dir :messages))

(defn load-messages [dir]
  (let [f (messages-file dir)]
    (if (fs/exists? f)
      (->> (fs/read-all-lines f) (remove str/blank?) (mapv #(json/parse-string % true)))
      [])))

(defn append! [dir msg]
  (fs/create-dirs dir)
  (spit (messages-file dir) (str (json/generate-string msg) "\n") :append true)
  msg)

(defn new-id
  "A new conversation's id, its start time."
  []
  (.format (java.time.LocalDateTime/now) (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd-HHmmss-SSS")))

(defn- searchable
  "A message's text for search: its content and its tool calls' arguments."
  [{:keys [content tool_calls]}]
  (str/join "\n" (remove str/blank? (cons (when (string? content) content)
                                          (map #(get-in % [:function :arguments]) tool_calls)))))

(defn search-chain
  "Every message of DIR's whole rollover chain, from its root on, whose content
  or tool-call arguments match PATTERN, a regex or a string that ignores case
  unless it has a capital, oldest first. Each hit is {:session :sessions :dir
  :index :role :text :at}, where :session counts from 1 at the root, :index is
  the message's place in its own transcript and :at where in :text the first
  match starts."
  [dir pattern]
  (let [re (if (string? pattern)
             (re-pattern (cond->> pattern (= pattern (str/lower-case pattern)) (str "(?i)")))
             pattern)
        dirs (conversation/chain (conversation/root dir))]
    (for [[n d] (map-indexed vector dirs)
          [i m] (map-indexed vector (load-messages d))
          :let [text (searchable m)
                matcher (re-matcher re text)]
          :when (.find matcher)]
      {:session (inc n) :sessions (count dirs) :dir d :index i :role (:role m) :text text :at (.start matcher)})))

(defn- prompts-file [dir] (conversation/file dir :prompts))

(defn load-prompts
  "Every recorded {:at :time :model :effort :system :tool-description}, oldest
  first, where :at is the message count when the prompt took effect."
  [dir]
  (let [f (prompts-file dir)]
    (if (fs/exists? f)
      (->> (fs/read-all-lines f) (remove str/blank?) (mapv #(json/parse-string % true)))
      [])))

(defn append-prompt! [dir prompt]
  (fs/create-dirs dir)
  (spit (prompts-file dir) (str (json/generate-string prompt) "\n") :append true)
  prompt)
