#!/usr/bin/env snabb
;; A stand-in for `claude -p --input-format stream-json --output-format
;; stream-json`, for tests: it checks the flags the app must pass, then
;; answers each user message with scripted text streamed as deltas.
;; FAKE_CLAUDE_LOG names a file that gets one EDN line per start and turn.
(require '[cheshire.core :as json] '[clojure.string :as str])

(def args (vec *command-line-args*))
(defn arg [flag] (some (fn [[a b]] (when (= a flag) b)) (partition 2 1 args)))
(defn log! [x] (when-let [f (System/getenv "FAKE_CLAUDE_LOG")] (spit f (str (pr-str x) "\n") :append true)))

(let [sp (arg "--system-prompt-file")]
  (when-not (and sp (.exists (java.io.File. sp)) (str/includes? (slurp sp) "Socratic Tutor"))
    (binding [*out* *err*] (println "fake claude: no system prompt file with the skill"))
    (System/exit 2)))
(log! {:start args})

(def session (or (arg "--session-id") (arg "--resume")))

(defn out! [m] (println (json/generate-string m)) (flush))

(defn reply-for [text n]
  (cond
    (str/starts-with? text "Teach me Your laptop")
    (str "Let's start from what you saw on the screen.\n\n[[5.4.2-3]]\n\n"
         "Question 1: when a GPU is asked to draw, does the drawing happen before the call returns?"
         "<app>{\"phase\": \"diagnostic\", \"skills\": ["
         "{\"id\": \"gpu-async\", \"name\": \"GPU work is asynchronous\", \"level\": 0}], \"cards\": []}</app>")
    (str/starts-with? text "Teach me")
    (str "We'll work on the Forum scene. I'll start with a few questions, one at a time.\n\n"
         "Here is where Antony begins:\n\n[[3.2.82-83]]\n\n"
         "Question 1: why does Antony say he comes to bury Caesar, not to praise him?"
         "<app>{\"phase\": \"diagnostic\", \"skills\": ["
         "{\"id\": \"antony-irony\", \"name\": \"Antony's irony\", \"level\": 0},"
         "{\"id\": \"crowd\", \"name\": \"The crowd's mood\", \"level\": 0}], \"focus\": \"antony-irony\", \"cards\": []}</app>")
    (= text "show progress")
    "Topic: Act 3, Scene 2\nAntony's irony  [██░░░]  2/5\n\nWhat does the refrain do on its third repetition?<app>{\"cards\": []}</app>"
    :else
    (str "Not quite. If Brutus is honourable, why does Antony keep repeating it after each fact?\n\n[[3.2.95-96]]"
         "<app>{\"phase\": \"teaching\", \"skills\": ["
         "{\"id\": \"antony-irony\", \"name\": \"Antony's irony\", \"level\": 1},"
         "{\"id\": \"crowd\", \"name\": \"The crowd's mood\", \"level\": 0}], \"focus\": \"antony-irony\", "
         "\"cards\": [{\"kind\": \"rhetoric\", \"refs\": [\"3.2.82-96\"], "
         "\"front\": \"How does Antony turn 'Brutus is an honorable man' against Brutus?\", "
         "\"back\": \"He repeats it after each fact that contradicts it, until it sounds ironic.\"},"
         "{\"kind\": \"quote\", \"refs\": [\"9.9.9\"], \"front\": \"bad ref\", \"back\": \"dropped\"}]}</app>")))

(doseq [[n line] (map-indexed vector (line-seq (java.io.BufferedReader. *in*)))]
  (let [m (json/parse-string line true)
        text (get-in m [:message :content 0 :text])
        reply (reply-for text n)
        delay-ms (parse-long (or (System/getenv "FAKE_CLAUDE_DELAY_MS") "20"))]
    (log! {:turn text :session session})
    (doseq [chunk (map #(apply str %) (partition-all 24 reply))]
      (Thread/sleep delay-ms)
      (out! {:type "stream_event" :event {:type "content_block_delta" :delta {:type "text_delta" :text chunk}}}))
    (out! {:type "result" :subtype "success" :is_error false :result reply :session_id session})))
