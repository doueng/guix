#!/usr/bin/env snabb
;; Scan Claude Code transcripts (~/.claude/projects/**/*.jsonl) and write one
;; EDN record per session: API calls (deduped by requestId) and every piece of
;; content added to the context, tagged by kind, with the call index at which
;; it entered.  Usage: bb scan.bb SINCE-YYYY-MM-DD OUT.edn
(require '[cheshire.core :as json] '[babashka.fs :as fs] '[clojure.string :as str])

(def since (or (first *command-line-args*) "2026-11-12"))
(def out (or (second *command-line-args*) "/tmp/token-diet-sessions.edn"))
(def root (str (fs/home) "/.claude/projects"))

(defn code-kind [code]
  (let [c (or code "")]
    (cond
      (re-find #"\(super-threads|super-thread\b|\(thread-read" c) :repl/super-threads
      (re-find #"\(job-wait|job-status|\.log\"" c) :repl/job-log
      (re-find #"\((shot|look)\b" c) :repl/visual
      (re-find #"\(delegate\b" c) :repl/delegate
      (re-find #"\(history\b" c) :repl/history
      (re-find #"\((edit!|write!|explainer!)" c) :repl/edit
      (re-find #"\(read-lines|\(slurp|\(println \(slurp" c) :repl/file-read
      (re-find #"\(grep\b" c) :repl/grep
      (re-find #"\(super-(ask|note|milestone|done|answered|failed|vent)" c) :repl/super-verb
      (re-find #"\((\$|sh)\s" c) :repl/shell
      :else :repl/other)))

(defn tool-kind [name input]
  (cond
    (and name (str/ends-with? name "__clojure")) (code-kind (get input "code"))
    (= name "Read") :cc/Read
    (= name "Bash") :cc/Bash
    (#{"Grep" "Glob"} name) :cc/search
    (#{"Edit" "Write" "MultiEdit"} name) :cc/edit
    (#{"WebFetch" "WebSearch"} name) :cc/web
    (#{"Task" "Agent"} name) :cc/subagent
    :else (keyword "tool" (str name))))

(defn content-chars [c]
  (cond (string? c) [(count c) 0 0]
        (sequential? c)
        (reduce (fn [[t i b] blk]
                  (case (get blk "type")
                    "text" [(+ t (count (get blk "text" ""))) i b]
                    "image" [t (inc i) (+ b (count (get-in blk ["source" "data"] "")))]
                    [(+ t (count (json/generate-string blk))) i b]))
                [0 0 0] c)
        :else [0 0 0]))

(defn user-text-kind [s first?]
  (cond first? :prompt/first
        (str/includes? s "This session is being continued") :prompt/compaction-summary
        (str/starts-with? s "[Mail") :prompt/mail
        (str/starts-with? s "<system-reminder>") :prompt/system-reminder
        (re-find #"^\[(Continued|Rollover|Resum)" s) :prompt/continuation
        :else :prompt/other))

(defn scan-file [f]
  (let [lines (with-open [r (clojure.java.io/reader (str f))] (vec (line-seq r)))
        st (volatile! {:calls [] :items [] :tools {} :seen #{} :first-prompt nil
                       :user-count 0 :meta {}})]
    (doseq [ln lines]
      (when (str/starts-with? ln "{")
        (let [m (try (json/parse-string ln) (catch Exception _ nil))
              t (get m "type") msg (get m "message") side (get m "isSidechain")]
          (when (and m (nil? (get-in @st [:meta :cwd])) (get m "cwd"))
            (vswap! st assoc :meta {:cwd (get m "cwd") :session (get m "sessionId")
                                    :version (get m "version") :entry (get m "entrypoint")}))
          (cond
            (= t "assistant")
            (let [rid (or (get m "requestId") (get msg "id")) u (get msg "usage")
                  ncall (count (:calls @st))]
              (when (and u (not ((:seen @st) rid)))
                (vswap! st (fn [s] (-> s (update :seen conj rid)
                                       (update :calls conj
                                               {:ts (get m "timestamp") :model (get msg "model")
                                                :effort (get m "effort") :side (boolean side)
                                                :in (get u "input_tokens" 0)
                                                :c5 (get-in u ["cache_creation" "ephemeral_5m_input_tokens"]
                                                            (get u "cache_creation_input_tokens" 0))
                                                :c1 (get-in u ["cache_creation" "ephemeral_1h_input_tokens"] 0)
                                                :cr (get u "cache_read_input_tokens" 0)
                                                :out (get u "output_tokens" 0)
                                                :think (get-in u ["output_tokens_details" "thinking_tokens"] 0)})))))
              (let [at (dec (count (:calls @st)))]
                (doseq [blk (get msg "content")]
                  (case (get blk "type")
                    "tool_use" (let [k (tool-kind (get blk "name") (get blk "input"))
                                     ic (count (json/generate-string (get blk "input")))]
                                 (vswap! st #(-> % (assoc-in [:tools (get blk "id")] k)
                                                 (assoc-in [:codes (get blk "id")] (let [s (or (get-in blk ["input" "code"]) (get-in blk ["input" "file_path"]) (get-in blk ["input" "command"]) "")] (subs s 0 (min 300 (count s)))))
                                                 (update :items conj [at :assistant/tool-input ic 0 0 k]))))
                    "text" (vswap! st update :items conj [at :assistant/text (count (get blk "text" "")) 0 0 nil])
                    "thinking" (vswap! st update :items conj [at :assistant/thinking (count (get blk "thinking" "")) 0 0 nil])
                    nil))))

            (= t "user")
            (let [c (get msg "content") at (count (:calls @st))]
              (if (string? c)
                (let [k (user-text-kind c (nil? (:first-prompt @st)))]
                  (vswap! st #(cond-> (update % :items conj [at k (count c) 0 0 nil])
                                (nil? (:first-prompt %)) (assoc :first-prompt (subs c 0 (min 400 (count c)))))))
                (doseq [blk c]
                  (case (get blk "type")
                    "tool_result" (let [[tc ic ib] (content-chars (get blk "content"))
                                        k (get-in @st [:tools (get blk "tool_use_id")] :tool/unknown)]
                                    (vswap! st update :items conj [at :result tc ic ib k (get-in @st [:codes (get blk "tool_use_id")])]))
                    "text" (let [s (get blk "text" "") k (user-text-kind s (nil? (:first-prompt @st)))]
                             (vswap! st #(cond-> (update % :items conj [at k (count s) 0 0 nil])
                                           (nil? (:first-prompt %)) (assoc :first-prompt (subs s 0 (min 400 (count s)))))))
                    "image" (vswap! st update :items conj [at :prompt/image 0 1 (count (get-in blk ["source" "data"] "")) nil])
                    nil))))
            (and (= t "system") (= (get m "subtype") "compact_boundary"))
            (vswap! st update :items conj [(count (:calls @st)) :compact-boundary 0 0 0 nil])
            :else nil))))
    (let [s @st]
      (assoc (:meta s) :file (str (fs/relativize root f)) :project (str (fs/file-name (fs/parent f)))
             :first-prompt (:first-prompt s) :calls (:calls s) :items (:items s)))))

(def files (->> (fs/glob root "**.jsonl")
                (filter #(pos? (compare (str (fs/last-modified-time %)) since)))
                (sort-by #(- (fs/size %)))))
(binding [*out* *err*] (println (count files) "files"))
(def results (doall (pmap (fn [f] (try (scan-file f) (catch Throwable e {:file (str f) :error (str e)}))) files)))
(spit out (pr-str (vec results)))
(binding [*out* *err*] (println "wrote" out (count results)))