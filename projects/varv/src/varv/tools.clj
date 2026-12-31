(ns varv.tools
  "Reusable REPL helpers loaded into every varv session's user namespace:
  file reading/searching/editing, detached jobs, shell commands, screenshots,
  explainers, images and delegation."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [edamame.core :as edamame]
            [varv.boundary :as boundary]
            [varv.conversation :as conversation]
            [varv.docs :as docs]
            [varv.explainer :as explainer]
            [varv.heavy :as heavy]
            [varv.llm :as llm]
            [varv.outline :as outline-mod]
            [varv.super.client :as client]
            [varv.sysenv :as sysenv]
            [varv.wf-cache :as wf-cache]))

(def eval-deadline (atom nil))

(def deadline-margin-ms 10000)

(def ^:private idle-budget-ms
  "The budget when no evaluation deadline is live, as for a form sent from CIDER."
  90000)

(defn budget-ms
  "Milliseconds a helper may block in this evaluation."
  []
  (let [left (some-> @eval-deadline (- (System/currentTimeMillis)))]
    (if (and left (pos? left))
      (max 0 (- left deadline-margin-ms))
      idle-budget-ms)))

(def live-sh
  "Pid files of sh commands in flight. They run detached, so an interrupt has to stop them by hand."
  (atom #{}))

(def ^:private job-suffixes
  "Every file a job keeps, but the .waiting marker."
  [".cmd" ".run" ".log" ".err" ".exit" ".pid" ".start" ".boot" ".tree"])

(defn kill-running!
  "Stop every sh command in flight, each with its process group."
  []
  (doseq [f @live-sh :when (fs/exists? f)
          :let [pid (str/trim (slurp f))] :when (seq pid)]
    (p/shell {:continue true :out :discard :err :discard} "kill" "-TERM" "--" (str "-" pid))
    (doseq [suffix (conj job-suffixes ".waiting")]
      (fs/delete-if-exists (str/replace f #"\.pid$" suffix))))
  (reset! live-sh #{})
  nil)

(defn- distance
  [a b]
  (peek (reduce (fn [prev [i ca]]
                  (reduce (fn [row [j cb]]
                            (conj row (min (inc (peek row)) (inc (prev (inc j)))
                                           (+ (prev j) (if (= ca cb) 0 1)))))
                          [(inc i)] (map-indexed vector b)))
                (vec (range (inc (count b)))) (map-indexed vector a))))

(defn similar-names
  "Up to three names close to the unresolved symbol named SYM: from user's namespace map, or from the publics of the
  namespace an alias names for a/b."
  [sym]
  (let [[alias nm] (if-let [[_ a n] (re-matches #"(.+)/(.+)" sym)] [a n] [nil sym])
        target (when alias (or (get (ns-aliases 'user) (symbol alias)) (find-ns (symbol alias))))
        names (map str (keys (if alias (some-> target ns-publics) (ns-map 'user))))
        close? #(or (str/includes? % nm) (and (>= (count %) 4) (str/includes? nm %)))]
    (->> names
         (remove #{nm})
         (map (juxt #(distance nm %) identity))
         (filter (fn [[d n]] (or (close? n) (<= d (max 1 (quot (count nm) 3))))))
         sort (take 3) (map second)
         (map #(if alias (str alias "/" %) %)))))

(defn clip
  "Safely truncate string S to at most N chars (default 2000), never throwing on short strings."
  ([s] (clip s 2000))
  ([s n]
   (let [s (str (or s ""))
         n (max 0 (long n))]
     (if (> (count s) n)
       (str (subs s 0 n) "\n[output truncated]")
       s))))

(defn slice
  "Safe substring of S from index FROM (default 0) taking at most N chars, clamped to S's bounds."
  ([s from] (slice s from (count (str (or s "")))))
  ([s from n]
   (let [s (str (or s ""))
         len (count s)
         a (min len (max 0 (long from)))
         b (min len (+ a (max 0 (long n))))]
     (subs s a b))))

(def delegate-system
  "You are a delegated agent working for another agent. Your one tool, bash, runs in the working directory. Do the brief and nothing else. Do not edit tracked files in the working directory. Run every check you report, and never report a check you did not run. End with the report format the brief asks for.")

(def bash-tool
  {:type "function"
   :function {:name "bash"
              :description "Run a bash command in the working directory. Each call is a fresh shell. Returns the exit code, stdout and stderr."
              :parameters {:type "object" :properties {:command {:type "string"}} :required ["command"]}}})

(defn- run-bash [command]
  (clip (try (let [_ (boundary/command! command)
                   {:keys [exit out err]} (p/shell {:continue true :out :string :err :string :timeout 600000}
                                                   "bash" "-c" command)]
               (str "exit " exit "\n" out err))
             (catch Exception e (str "error: " (ex-message e))))
        20000))

(def delegate-model "claude/claude-sonnet-5-5")

(defn- openrouter-delegate [model brief max-turns]
  (let [sample (llm/openrouter model)]
    (loop [messages [{:role "system" :content delegate-system} {:role "user" :content brief}]
           turn 0
           tokens 0]
      (let [{:keys [message usage]} (sample {:messages messages :tools [bash-tool] :effort "medium"} {})
            tokens (+ tokens (or (:input usage) 0) (or (:output usage) 0))
            calls (:tool_calls message)
            messages (conj messages (cond-> {:role "assistant" :content (or (:content message) "")}
                                      (seq calls) (assoc :tool_calls calls)))]
        (cond (empty? calls) {:reply (:content message) :turns turn :total-tokens tokens}
              (>= turn max-turns) {:reply "Stopped at the turn limit." :turns turn :total-tokens tokens}
              :else (recur (into messages
                                 (for [{:keys [id function]} calls]
                                   {:role "tool" :tool_call_id id
                                    :content (run-bash (:command (json/parse-string (:arguments function) true)))}))
                           (inc turn)
                           tokens))))))

(defn- claude-delegate [model brief]
  (let [{:keys [exit out err]} (p/shell {:continue true :in brief :out :string :err :string :timeout 1200000}
                                        (or (System/getenv "VARV_CLAUDE") "claude")
                                        "-p" "--model" model "--output-format" "json"
                                        "--system-prompt" delegate-system
                                        "--tools" "Bash,Read,Grep,Glob" "--allowedTools" "Bash,Read,Grep,Glob"
                                        "--setting-sources" "" "--strict-mcp-config" "--mcp-config" "{\"mcpServers\":{}}")
        {:keys [result is_error num_turns usage]} (try (json/parse-string out true) (catch Exception _ nil))]
    (when (or (not= 0 exit) is_error (nil? result))
      (throw (ex-info (str "claude delegate failed (exit " exit "): " (or result err out)) {})))
    {:reply result
     :turns num_turns
     :total-tokens (reduce + (map #(or (get usage %) 0)
                                  [:input_tokens :cache_creation_input_tokens :cache_read_input_tokens :output_tokens]))}))

(defn delegate
  "Run BRIEF in a fresh conversation with one bash tool. MODEL is varv-style: claude/ runs Claude Code, openrouter/ runs
  the bash loop, which stops after MAX-TURNS tool rounds. Returns {:reply :turns :total-tokens}."
  [brief & {:keys [model max-turns] :or {model delegate-model max-turns 40}}]
  (cond (str/starts-with? model "claude/") (claude-delegate (subs model (count "claude/")) brief)
        (str/starts-with? model "openrouter/") (openrouter-delegate (subs model (count "openrouter/")) brief max-turns)
        :else (throw (ex-info (str "Unknown provider in " model "; use claude/ or openrouter/") {}))))

(def ^:private binary-extensions
  #{"zip" "tar" "gz" "tgz" "bz2" "xz" "7z" "rar" "exe" "dll" "so" "dylib" "class" "jar" "war" "wasm"
    "doc" "docx" "xls" "xlsx" "ppt" "pptx" "odt" "ods" "odp" "pdf" "bin" "dat" "obj" "o" "a" "lib"
    "pyc" "pyo" "png" "jpg" "jpeg" "gif" "webp" "bmp" "ico" "mp3" "mp4" "mov" "avi" "ogg" "wav" "flac"})

(defn- binary? [path ^bytes bs]
  (let [sample (take 4096 bs)
        control (count (filter #(or (< -1 % 9) (< 13 % 32)) sample))]
    (or (contains? binary-extensions (some-> (re-find #"\.([^./]+)$" (str/lower-case (str path))) second))
        (some zero? sample)
        (and (seq sample) (> (quot (* 100 control) (count sample)) 30)))))

(defn- text-lines
  [s]
  (let [ls (str/split s #"\r?\n" -1)]
    (if (= "" (peek ls)) (pop ls) ls)))

(defn- nearby-path [path]
  (let [f (fs/path path) dir (or (fs/parent f) (fs/path ".")) target (str (fs/file-name f))]
    (when (fs/directory? dir)
      (when-let [[d near] (first (sort (for [c (fs/list-dir dir) :let [n (str (fs/file-name c))]]
                                         [(distance (str/lower-case target) (str/lower-case n)) n])))]
        (when (and (not= near target) (<= d (max 2 (quot (count target) 3))))
          (str (if (fs/parent f) (fs/path (fs/parent f) near) near)))))))

(defn- read-bytes [path]
  (when-not (fs/exists? path)
    (throw (ex-info (str "File not found: " path (some->> (nearby-path path) (format ". Did you mean `%s`?"))) {})))
  (fs/read-all-bytes path))

(def ^:private read-lines-chars
  "How much read-lines prints, under half the session's output cap so two batched calls never spill."
  3800)

(defn read-lines
  "Print N lines of PATH from line START, numbered, under a header with the file's line count. It stops early
  rather than print more than read-lines-chars, and then ends with the call that shows the next line."
  ([path] (read-lines path 1 200))
  ([path start n]
   (boundary/paths! "read" path)
   (let [bs (read-bytes path)
         _ (when (binary? path bs) (throw (ex-info (str "Cannot read binary file: " path) {})))
         lines (text-lines (str/replace-first (String. ^bytes bs "UTF-8") #"^\uFEFF" ""))
         total (count lines)
         offset (dec (max 1 start))
         width (count (str total))
         clip-line #(if (> (count %) 3000) (str (subs % 0 3000) " …[line truncated]") %)
         numbered (loop [acc [] chars 0 [i & is] (range offset (min (+ offset n) total))]
                    (let [l (some->> i lines clip-line (format (str "%" width "d: %s") (inc i)))]
                      (if (or (nil? l) (and (seq acc) (> (+ chars (count l)) read-lines-chars)))
                        acc
                        (recur (conj acc l) (+ chars (count l) 1) is))))
         end (+ offset (count numbered))]
     (println
      (cond (zero? total) "(empty file)"
            (>= offset total) (format "(%d lines total; offset %d is past end of file — nothing to show)" total (inc offset))
            :else (str (format "(%d lines total, showing lines %d-%d)\n\n" total (inc offset) end)
                       (str/join "\n" numbered)
                       (when (< end total) (format "\n\nnext: (read-lines %s %d)" (pr-str (str path)) (inc end)))))))))

(defn outline
  "Print a compact structural outline of PATH with 1-based line numbers (imports,
  types/fields, functions, contracts) so you can jump straight to (read-lines path line n).
  Optional OPTS map: {:all true :from line :max n :chars n}."
  ([path] (outline path {}))
  ([path opts]
   (boundary/paths! "read" path)
   (let [bs (read-bytes path)
         _ (when (binary? path bs) (throw (ex-info (str "Cannot read binary file: " path) {})))
         text (str/replace-first (String. ^bytes bs "UTF-8") #"^\uFEFF" "")]
     (println (outline-mod/render path text (or opts {}))))))

(defn history
  "Print the messages of this conversation's whole rollover chain, from its first session on, whose text or
  tool-call arguments match PATTERN (a regex, or a string that ignores case unless it has a capital), oldest
  first: each session's transcript path, then the line and role of each hit with the text around the match.
  Shows the first MAX (default 20). DIR is a conversation of the chain, by default this one."
  [pattern & {:keys [max dir] :or {max 20}}]
  (let [dir (or dir (some-> (System/getenv "VARV_PORT_FILE") fs/parent str)
                (throw (ex-info "history needs a varv conversation: pass :dir, as VARV_PORT_FILE is unset" {})))
        hits ((requiring-resolve 'varv.transcript/search-chain) dir pattern)
        snippet (fn [{:keys [text at]}]
                  (let [from (clojure.core/max 0 (- at 120))
                        to (min (count text) (+ at 300))]
                    (str (when (pos? from) "…") (str/replace (subs text from to) #"\s+" " ") (when (< to (count text)) "…"))))
        shown (take max hits)]
    (println
     (if (empty? hits)
       (str "No message in this chain matches " (pr-str (str pattern)) ".")
       (str/join "\n"
                 (concat
                  (mapcat (fn [[{:keys [session sessions] d :dir} :as hs]]
                            (cons (format "session %d of %d: %s" session sessions (conversation/file d :messages))
                                  (map #(format "  line %d %s: %s" (inc (:index %)) (:role %) (snippet %)) hs)))
                          (partition-by :session shown))
                  (when (> (count hits) max)
                    [(format "%d more; pass :max or narrow the pattern." (- (count hits) max))])))))))

(defn default-minne-state-dir
  "Resolve the directory holding minne.db and minne.vecidx."
  []
  (or (not-empty (System/getenv "MINNE_STATE_DIR"))
      (let [xdg (or (not-empty (System/getenv "XDG_DATA_HOME"))
                    (str (fs/path (fs/home) ".local" "share")))]
        (str (fs/path xdg "minne")))))

(defn resolve-minne-bin
  "Locate the minne CLI executable: explicit BIN (strict when provided), MINNE_BIN env,
  repo-relative projects/minne/bin/minne, or minne on PATH. Returns an absolute path string or nil."
  ([] (resolve-minne-bin nil))
  ([bin]
   (let [exec? #(and (some? %) (not (str/blank? (str %))) (fs/executable? %))
         ancestors (fn [start] (when start (take-while some? (iterate fs/parent (fs/canonicalize start)))))
         src-root (some-> (io/resource "varv/tools.clj") io/file fs/parent)
         repo-bins (keep #(let [cand (fs/path % "projects" "minne" "bin" "minne")]
                            (when (exec? cand) (str cand)))
                         (concat (ancestors (fs/cwd)) (ancestors src-root)))]
     (if (some? bin)
       (when (exec? bin) (str (fs/canonicalize bin)))
       (cond
         (exec? (System/getenv "MINNE_BIN")) (str (fs/canonicalize (System/getenv "MINNE_BIN")))
         (seq repo-bins) (first repo-bins)
         :else (some-> (fs/which "minne") str))))))

(def ^:private memory-search-modes #{"auto" "fts5" "dense" "hybrid"})

(defn- default-varv-session-id []
  (or (some-> (System/getenv "MINNE_SESSION") str/trim not-empty)
      (some-> (System/getenv "VARV_PORT_FILE") fs/parent fs/file-name str/trim not-empty)))

(defn memory-search-args
  "Build validated CLI arguments for `minne search` from QUERY and OPTS."
  [query {:keys [limit budget mode archived? status state-dir model-dir telemetry-log verify? caller session wf-run]
          :or {limit 5 budget 1500 mode :auto archived? true verify? true caller "varv"}}]
  (let [q (str/trim (str (or query "")))
        n-limit (clojure.core/max 1 (min 20 (long (or limit 5))))
        n-budget (clojure.core/max 32 (min 4000 (long (or budget 1500))))
        mode-str (let [m (name (or mode :auto))]
                   (if (memory-search-modes m) m "auto"))
        sess (or (some-> session str str/trim not-empty) (default-varv-session-id))
        run-id (or (some-> wf-run str str/trim not-empty)
                   (some-> (System/getenv "WF_RUN") str/trim not-empty))]
    (when (seq q)
      (cond-> ["search"
               "--mode" mode-str
               "--limit" (str n-limit)
               "--budget" (str n-budget)
               "--caller" (str (or (not-empty caller) "varv"))]
        sess (conj "--session" sess)
        run-id (conj "--wf-run" run-id)
        (not archived?) (conj "--no-archived")
        (not verify?) (conj "--no-verify")
        (some-> status str/trim not-empty) (conj "--status" (str/trim (str status)))
        (some-> state-dir str not-empty) (conj "--state-dir" (str state-dir))
        (some-> model-dir str not-empty) (conj "--model-dir" (str model-dir))
        (some-> telemetry-log str not-empty) (conj "--telemetry-log" (str telemetry-log))
        true (conj "--" q)))))

(defn memory-search
  "Search local indexed repo docs, archive post-mortems and second-brain notes via minne
  (FTS5 BM25 + optional CPU ONNX bge-small hybrid RRF), printing bounded read-only results
  (default <= 1500 tokens) with exact paths, line/byte ranges, doc status, freshness date,
  and Xanadu-verified snippets. Degrades gracefully if minne or its index is not built yet.
  Options: :limit (default 5), :budget (default 1500), :mode (:auto|:fts5|:dense|:hybrid),
  :archived? (default true), :status, :state-dir, :model-dir, :minne-bin, :telemetry-log, :verify?."
  [query & {:keys [limit budget mode archived? status state-dir model-dir minne-bin telemetry-log verify?]
            :or {limit 5 budget 1500 mode :auto archived? true verify? true}
            :as opts}]
  (let [args (memory-search-args query (assoc opts :limit limit :budget budget :mode mode
                                              :archived? archived? :verify? verify?))]
    (if-not args
      (println "memory-search requires a non-empty query string.")
      (let [bin (resolve-minne-bin minne-bin)
            sdir (or (some-> state-dir str not-empty) (default-minne-state-dir))
            db (fs/path sdir "minne.db")]
        (cond
          (nil? bin)
          (println "minne CLI not found; install projects/minne/bin/minne or set MINNE_BIN.")

          (not (fs/regular-file? db))
          (println (format "minne index not built yet at %s. Run: %s index --state-dir %s"
                           (str db) bin sdir))

          :else
          (let [full-args (if (some-> state-dir str not-empty)
                            args
                            (let [idx (.indexOf ^java.util.List args "--")]
                              (into (subvec args 0 idx) (concat ["--state-dir" sdir] (subvec args idx)))))
                timeout-ms (min 15000 (clojure.core/max 2000 (budget-ms)))
                {:keys [exit out err]} (try
                                         (apply p/shell {:continue true :out :string :err :string :timeout timeout-ms}
                                                bin full-args)
                                         (catch Exception e
                                           {:exit -1 :out "" :err (ex-message e)}))]
            (cond
              (zero? exit) (println (str/trimr out))
              (= -1 exit) (println (str "minne search unavailable: " err))
              :else (println (str "minne search failed (exit " exit "): "
                                  (str/trim (or (not-empty err) out)))))))))))

(defn- decode-for-edit
  [path]
  (let [bs (read-bytes path)
        text (try (str (.decode (.newDecoder java.nio.charset.StandardCharsets/UTF_8) (java.nio.ByteBuffer/wrap bs)))
                  (catch java.nio.charset.CharacterCodingException _
                    (throw (ex-info "file is not valid UTF-8; refusing to edit so its other bytes are not corrupted. Use sh with sed or perl." {}))))
        bom? (str/starts-with? text "\uFEFF")
        text (cond-> text bom? (subs 1))
        crlf (count (re-seq #"\r\n" text))
        lf (- (count (re-seq #"\n" text)) crlf)]
    {:content (str/replace text "\r\n" "\n") :bom? bom? :crlf crlf :lf lf}))

(defn- reencode [{:keys [bom? crlf lf]} content]
  (let [crlf? (and (pos? crlf) (>= crlf lf))]
    {:text (str (when bom? "\uFEFF") (cond-> content crlf? (str/replace "\n" "\r\n")))
     :note (when (and (pos? crlf) (pos? lf))
             (format "note: file had mixed line endings (%d CRLF, %d LF); normalized to %s." crlf lf (if crlf? "CRLF" "LF")))}))

(defn- block-matches
  [lines size-at]
  (let [starts (vec (reductions + 0 (map #(inc (count %)) lines)))]
    (for [i (range (count lines))
          :let [size (size-at i)]
          :when size]
      [(starts i) (dec (starts (+ i size)))])))

(defn- trimmed-block
  [trimmed olds i]
  (let [n (count olds)]
    (when (<= (+ i n) (count trimmed))
      (loop [k 0]
        (cond (= k n) n
              (= (nth trimmed (+ i k)) (nth olds k)) (recur (inc k)))))))

(defn- squashed-block
  [squashed n ^String want i]
  (let [end (min (count squashed) (+ i n 5))
        full (count want)]
    (loop [k i pos 0]
      (cond
        (and (= pos full) (>= (- k i) n)) (- k i)
        (< k end)
        (let [line (nth squashed k)
              piece (cond (= "" line) ""
                          (zero? pos) (str/triml line)
                          :else (str " " line))]
          (cond (.startsWith want ^String piece (int pos)) (recur (inc k) (+ pos (count piece)))
                ;; trimr also drops Unicode spaces, which \s does not match.
                (= (subs want pos) (str/trimr piece)) (recur (inc k) full)))))))

(defn- find-matches
  [content old]
  (let [squash #(str/replace (str/replace % #"\s+" " ") #"^ | $" "")
        lines (delay (str/split content #"\n" -1))
        olds (str/split old #"\n" -1)
        want (str/trim (squash old))]
    (or (when-let [hits (seq (loop [from 0 acc []]
                               (if-let [i (str/index-of content old from)]
                                 (recur (+ i (count old)) (conj acc [i (+ i (count old))]))
                                 acc)))]
          [hits nil])
        (when-let [hits (seq (block-matches @lines (partial trimmed-block (mapv str/trim @lines) (mapv str/trim olds))))]
          [hits "line-trimmed"])
        (when-let [hits (and (seq want)
                             (seq (block-matches @lines (partial squashed-block (mapv squash @lines) (count olds) want))))]
          [hits "whitespace-normalized"]))))

(defn- disjoint [ranges]
  (reduce (fn [kept [s e]] (if (and (seq kept) (< s (second (peek kept)))) kept (conj kept [s e])))
          [] (sort ranges)))

(defn- line-count [s] (count (text-lines s)))

(defn- distance-floor
  [freqs-a len-a freqs-b len-b]
  (- (max len-a len-b)
     (reduce-kv (fn [n c k] (+ n (min k (get freqs-b c 0)))) 0 freqs-a)))

(defn- closest-line
  [content old]
  (when-let [needle (some->> (str/split old #"\n") (map str/trim) (remove str/blank?) first)]
    (let [n (count needle)]
      (when (<= 3 n 200)
        (let [freqs (frequencies needle)
              candidates (for [[i line] (map-indexed vector (str/split content #"\n" -1))
                               :let [t (str/trim line)]
                               :when (and (seq t) (<= (count t) 260) (<= (abs (- (count t) n)) (max 4 (quot n 2))))
                               :let [least (distance-floor freqs n (frequencies t) (count t))]
                               :when (<= least (max 3 (quot n 2)))]
                           [least (inc i) line t])
              distance (memoize distance)
              [d ln line] (reduce (fn [best [least ln line t]]
                                    (if (and best (pos? (compare [least ln] (subvec best 0 2))))
                                      (reduced best)
                                      (let [found [(distance needle t) ln line]]
                                        (if (or (nil? best) (neg? (compare (subvec found 0 2) (subvec best 0 2)))) found best))))
                                  nil (sort-by (juxt first second) candidates))]
          (when (and d (<= d (max 3 (quot n 2))))
            [ln (if (> (count line) 140) (str (subs line 0 140) "…") line)]))))))

(defn- show-diff [path content pos old new]
  (let [lines (text-lines content)
        at (count (filter #{\newline} (subs content 0 pos)))
        from (max 0 (- at 3))
        after (min (+ at (line-count old)) (count lines))
        until (min (+ after 3) (count lines))
        ctx (+ (- at from) (- until after))]
    (str "\n--- a/" path "\n+++ b/" path "\n"
         (format "@@ -%d,%d +%d,%d @@\n" (inc from) (+ (line-count old) ctx) (inc from) (+ (line-count new) ctx))
         (str/join (concat (map #(str " " % "\n") (subvec lines from at))
                           (map #(str "-" % "\n") (text-lines old))
                           (map #(str "+" % "\n") (text-lines new))
                           (map #(str " " % "\n") (subvec lines after until)))))))

(defn- apply-edit
  [path content old new all]
  (when (empty? old) (throw (ex-info "OLD must not be empty. Provide the exact text to replace." {})))
  (let [old (str/replace old "\r\n" "\n")
        new (str/replace new "\r\n" "\n")
        [found fallback] (find-matches content old)
        ranges (disjoint found)
        line-of #(inc (count (filter #{\newline} (subs content 0 %))))]
    (when (empty? ranges)
      (let [near (closest-line content old)]
        (throw (ex-info (str "OLD not found in '" path "'.\nEnsure the exact text matches including whitespace and line endings. "
                             "Tried exact match, line-trimmed match, whitespace-normalized match, and indentation-flexible match."
                             (when near (str "\nClosest line (line " (first near) "): " (second near))))
                        {}))))
    (when (and (next ranges) (not all))
      (throw (ex-info (str "OLD matched " (count ranges) " times in " path ":\n"
                           (str/join "\n" (for [[s] (take 20 ranges)]
                                              (let [ln (line-of s)]
                                                (str "  Line " ln ": " (str/join (take 100 (nth (str/split content #"\n" -1) (dec ln))))))))
                           (when (> (count ranges) 20)
                             (let [more (- (count ranges) 20)] (str "\n  ... and " more " more match" (when (> more 1) "es"))))
                           "\n\nPass :all true to replace every occurrence, or include more surrounding context in OLD.") {})))
    (let [ranges (if all ranges [(first ranges)])
          [b e] (first ranges)
          delta (reduce + (for [[b e] ranges] (- (line-count new) (line-count (subs content b e)))))]
      {:content (reduce (fn [s [b e]] (str (subs s 0 b) new (subs s e))) content (reverse ranges))
       :summary (str "Applied edit" (when all (str " (" (count ranges) " replacements)"))
                     (when fallback (str " (matched via " fallback " fallback — exact text not found; whitespace/indent tolerated)"))
                     (when-not (zero? delta) (format " (%+d lines)" delta))
                     (let [ls (inc (or (str/last-index-of content "\n" (dec b)) -1))
                           nl-end? (and (> e b) (= \newline (.charAt content (dec e))))
                           le (if nl-end? (dec e) (or (str/index-of content "\n" e) (count content)))
                           old-lines (subs content ls le)
                           new-lines (str (subs content ls b)
                                          (if (and nl-end? (str/ends-with? new "\n")) (subs new 0 (dec (count new))) new)
                                          (when-not nl-end? (subs content e le)))]
                       (when (and (<= (line-count old-lines) 200) (<= (line-count new-lines) 200))
                         (show-diff path content ls old-lines new-lines))))})))

(defn- read-all [text]
  (edamame/parse-string-all text {:all true :auto-resolve (fn [_] 'x) :readers (fn [_] identity)
                                  :features #{:clj :bb} :read-cond :allow}))

(defn- read-all-chunked
  "Read TEXT like read-all, but one top-level chunk at a time: edamame's time grows much faster than linearly with
  input size (a 2500-line file took ~50 s). A chunk starts at a line that begins in column 0 with an opening
  bracket. A chunk that fails (a string holding such a line) falls back to reading the whole text."
  [text]
  (let [chunks (str/split text #"(?m)(?=^[(\[{])")]
    (try (run! read-all chunks)
         (catch Exception _ (read-all text)))))

(defn- parse-error
  [path text]
  (when (re-find #"\.(clj|cljc|cljs|bb|edn)$" (str path))
    (try (read-all-chunked text)
         nil
         (catch Exception e
           (let [m (ex-message e) {:keys [row col]} (ex-data e)]
             (if (and row (not (str/includes? m " at ["))) (str m " at [" row "," col "]") m))))))

(defn- syntax-gate!
  [path old-text new-text force]
  (when-not force
    (when-let [err (parse-error path new-text)]
      (when (or (nil? old-text) (nil? (parse-error path old-text)))
        (throw (ex-info (str "Refusing to write " path ": the result would not read: " err
                             ". The file is unchanged. Fix the text, or pass :force true to write it anyway.") {}))))))

(defn- replace-file! [path text]
  (let [tmp (fs/create-temp-file {:dir (fs/parent (fs/absolutize path)) :prefix ".edit-"})]
    (spit (str tmp) text)
    (when (fs/exists? path) (fs/set-posix-file-permissions tmp (fs/posix-file-permissions path)))
    (fs/move tmp path {:replace-existing true :atomic-move true})))

(defn write!
  "Write TEXT to PATH, creating parent directories, and return a summary with a diff against the old file (capped at
  60 lines). A .clj, .cljc, .cljs, .bb or .edn result that would not read is refused unless the old file already failed,
  or :force true."
  [path text & {:keys [force]}]
  (boundary/paths! "write" path)
  (let [text (str text)
        old (when (fs/exists? path) (slurp (str path)))]
    (syntax-gate! path old text force)
    (fs/create-dirs (fs/parent (fs/absolutize path)))
    (replace-file! path text)
    (str "Wrote " path " (" (line-count text) " lines"
         (if old (str ", was " (line-count old) ")") ", new file)")
         (when (and old (not= old text))
           (let [d (:out (p/shell {:out :string :err :string :continue true :in old}
                                  "diff" "-u" "--label" (str "a/" path) "--label" (str "b/" path) "-" (str path)))
                 ls (str/split-lines d)]
             (str "\n" (str/join "\n" (take 60 ls))
                  (when (> (count ls) 60) (str "\n... " (- (count ls) 60) " more diff lines"))))))))

(defn edit!
  "Replace OLD with NEW in PATH and return a summary with a diff. OLD must match once, or pass :all true.
  Whitespace and indentation drift in OLD is tolerated, and the summary says when it was. (edit! path [[old new] ...])
  applies each pair in order and writes the file only when every pair matched. A Clojure or EDN file that would stop
  reading is left unchanged unless :force true."
  [path old & more]
  (boundary/paths! "edit" path)
  (let [[edits {:keys [all force]}] (if (string? old)
                                      [[[old (first more)]] (apply hash-map (rest more))]
                                      [old (apply hash-map more)])
        {:keys [content] :as src} (decode-for-edit path)
        [result summaries] (reduce (fn [[c acc] [i [o n]]]
                                     (let [{c :content s :summary}
                                           (try (apply-edit path c o n all)
                                                (catch clojure.lang.ExceptionInfo e
                                                  (throw (if (next edits)
                                                           (ex-info (str "Edit " (inc i) " of " (count edits) " failed, so " path " is unchanged. " (ex-message e)) {})
                                                           e))))]
                                       [c (conj acc s)]))
                                   [content []] (map-indexed vector edits))
        _ (syntax-gate! path content result force)
        {:keys [text note]} (reencode src result)]
    (replace-file! path text)
    (str (str/join "\n" summaries) (when note (str "\n" note)))))

(defn- jobs-dir []
  (if-let [port (sysenv/getenv "VARV_PORT_FILE")]
    (conversation/file (fs/parent port) :jobs)
    (str (fs/path (fs/temp-dir) "varv-jobs"))))

(defn job-file [id suffix] (str (fs/path (jobs-dir) (str id suffix))))

(defn- heavy-command
  [cmd & opts]
  (apply heavy/command cmd opts))

(defn- super-port-file
  []
  (str (fs/path (client/super-dir) "port")))

(defn- wf-tree-fp [dir]
  (wf-cache/tree-fingerprint dir))

(defn- wf-cache-store! [dir cmd out err fp]
  (wf-cache/check-cache-store! dir cmd out err fp))

(defn- heavy-shim-env []
  (if-let [f (try (requiring-resolve 'varv.heavy/shim-env) (catch Exception _ nil))]
    (try (f) (catch Exception _ {}))
    {}))

(defn job
  "Start CMD with bash, detached from the REPL, in DIR (default the current directory). Returns the job id.
  SPLIT-ERR? keeps stderr in its own file. A heavy CMD, such as bb test, a guix build or a browser, waits for the
  machine-wide heavy-job slot first, up to a day, and says who holds it. HEAVY makes any CMD wait for it, for one whose
  words do not show that it is heavy. The controller mails this Worker when the job exits, but not before
  FOREGROUND-UNTIL, a time in ms, while the caller waits for the job itself."
  [cmd & {:keys [dir split-err? heavy foreground-until]}]
  (boundary/command! cmd :dir dir)
  (let [d (jobs-dir)
        id (str (System/currentTimeMillis) "-" (rand-int 1000))
        file #(str (fs/path d (str id %)))
        eff-dir (or dir (str (fs/cwd)))
        run (heavy-command cmd :dir dir :job? true :heavy heavy)
        extra (cond-> {}
                (= run cmd) (merge (heavy-shim-env)))
        fp (when (or (not= run cmd) (re-find #"(^|\s)(\S*/)?check\.sh(\s|$)" cmd))
             (wf-tree-fp eff-dir))]
    (fs/create-dirs d)
    (spit (file ".cmd") cmd)
    (when fp (spit (file ".tree") (pr-str {:dir eff-dir :fp fp})))
    (when-not (= run cmd) (spit (file ".run") run))
    (when foreground-until (spit (file ".waiting") (str foreground-until)))
    (p/shell {:dir eff-dir :in "" :out :discard :err :discard
              :extra-env (assoc extra "VARV_JOB" (str "echo $$ >" (pr-str (file ".pid"))
                                                      "; stat=$(cat /proc/$$/stat); rest=${stat##*) }; set -- $rest; shift 19; echo $1 >" (pr-str (file ".start"))
                                                      "; cat /proc/sys/kernel/random/boot_id >" (pr-str (file ".boot"))
                                                      "; bash " (pr-str (file (if (= run cmd) ".cmd" ".run"))) " >" (pr-str (file ".log")) " "
                                                      (if split-err? (str "2>" (pr-str (file ".err"))) "2>&1")
                                                      " </dev/null; echo $? >" (pr-str (file ".exit"))
                                                      "; [ -e " (pr-str (file ".waiting")) " ] || { p=$(<" (pr-str (super-port-file)) ") && exec 3<>/dev/tcp/127.0.0.1/$p && echo '{:command :poke}' >&3 && read -r -t 5 _ <&3; } 2>/dev/null"))}
             "setsid" "-f" "bash" "-c" "eval \"$VARV_JOB\"")
    id))

(defn- job-exit [id]
  (let [f (job-file id ".exit")]
    (when (fs/exists? f) (some-> (slurp f) str/trim not-empty parse-long))))

(defn- slurp-if [f] (if (fs/exists? f) (slurp f) ""))

(defn- lost-in-reboot?
  [id]
  (let [boot (str/trim (slurp-if (job-file id ".boot")))]
    (and (seq boot) (not= boot (str/trim (slurp "/proc/sys/kernel/random/boot_id"))))))

(defn- maybe-cache-job! [id exit cmd]
  (let [tf (job-file id ".tree")]
    (when (and (some? exit) (fs/exists? tf))
      (try
        (let [{:keys [dir fp]} (clojure.edn/read-string (slurp tf))]
          (fs/delete-if-exists tf)
          (when (and (zero? exit) fp (= fp (wf-tree-fp dir)))
            (wf-cache-store! dir cmd (slurp-if (job-file id ".log")) (slurp-if (job-file id ".err")) fp)))
        (catch Exception _ (fs/delete-if-exists tf))))))

(defn job-status
  "Job ID as {:id :cmd :done? :exit :log :tail}, with the last LINES (default 20) of output in :tail. A sh command
  that outlived its budget also has :err, the end of its stderr. A job the machine rebooted under has :lost? true."
  [id & {:keys [lines] :or {lines 20}}]
  (when-not (fs/exists? (job-file id ".cmd")) (throw (ex-info (str "no job " id) {:id id})))
  (let [end #(str/join "\n" (take-last lines (str/split-lines %)))
        cmd (slurp (job-file id ".cmd"))
        exit (job-exit id)]
    (when (some? exit)
      (spit (job-file id ".seen") "")
      (maybe-cache-job! id exit cmd))
    (cond-> {:id id :cmd cmd :done? (some? exit) :exit exit :log (job-file id ".log")
             :tail (when (fs/exists? (job-file id ".log")) (end (slurp (job-file id ".log"))))}
      (fs/exists? (job-file id ".err")) (assoc :err (end (slurp (job-file id ".err"))))
      (and (nil? exit) (lost-in-reboot? id)) (assoc :lost? true))))

(defn job-kill!
  "Stop a running detached job ID by sending SIGTERM (then SIGKILL) to its process group."
  [id]
  (when-not (fs/exists? (job-file id ".cmd")) (throw (ex-info (str "no job " id) {:id id})))
  (if (some? (job-exit id))
    {:id id :killed? false :reason :already-done}
    (let [pid (some-> (job-file id ".pid") slurp-if str/trim not-empty)]
      (when pid
        (p/shell {:continue true :out :discard :err :discard} "kill" "-TERM" "--" (str "-" pid))
        (Thread/sleep 150)
        (when (nil? (job-exit id))
          (p/shell {:continue true :out :discard :err :discard} "kill" "-KILL" "--" (str "-" pid))))
      (when (nil? (job-exit id))
        (spit (job-file id ".exit") "143\n"))
      {:id id :killed? (boolean pid) :pid pid})))

(def ^:private max-wait-ms 600000)

(defn- deadline-file
  []
  (some-> (System/getenv "VARV_PORT_FILE") fs/parent (conversation/file :deadline)))

(defn- move-deadline! [until]
  (spit (deadline-file) (str until))
  (reset! eval-deadline until))

(defn job-yield!
  "Mark detached job ID (or a collection of job IDs) for zero-token async wake:
  clears any .waiting suppression so the controller delivers exit status plus
  log tail to this Worker's mailbox as soon as each job completes. End your turn
  after calling this instead of polling job-wait."
  [& ids]
  (let [ids (vec (mapcat #(if (sequential? %) % [%]) ids))]
    (doseq [id ids]
      (fs/delete-if-exists (job-file id ".waiting")))
    {:yielding true
     :jobs ids
     :note "End your turn now; the controller will wake you with exit status and log tail when each job finishes."}))

(defn job-wait
  "Wait for job ID to finish, up to MS (default and most 600000), then return its job-status. Inside a varv evaluation
  the wait moves the evaluation's deadline, so it does not count against the budget. (job-wait id ms) and
  (job-wait id {:ms ms}) also work."
  [id & args]
  (let [[ms & opts] (if (number? (first args)) args (cons nil args))
        {:keys [lines] :or {lines 20} :as opts} (if (map? (first opts)) (first opts) (apply hash-map opts))
        ms (min (or ms (:ms opts) max-wait-ms) max-wait-ms)
        now (System/currentTimeMillis)
        margin deadline-margin-ms
        before @eval-deadline
        move? (and (deadline-file) before (> before now))
        end (+ now (if move? ms (min ms (budget-ms))))]
    (when move? (move-deadline! (max before (+ end margin))))
    (spit (job-file id ".waiting") (str end))
    (try
      (loop []
        (let [st (job-status id :lines lines)]
          (if (or (:done? st) (:lost? st) (>= (System/currentTimeMillis) end))
            st
            (do (Thread/sleep 250) (recur)))))
      (finally
        (fs/delete-if-exists (job-file id ".waiting"))
        (when move? (move-deadline! (max before (+ (System/currentTimeMillis) margin))))))))

(def ^:private spent-markers
  "The .waiting files of finished sh commands, as [file finished-at-ms]."
  (atom []))

(defn- retire-marker!
  [f]
  (let [now (System/currentTimeMillis)
        [before after] (swap-vals! spent-markers #(conj (filterv (fn [[_ at]] (< (- now at) 1000)) %) [f now]))]
    (doseq [[old] (remove (set after) before)] (fs/delete-if-exists old))))

(defn- shell-quote [s]
  (if (re-matches #"[\w@%+=:,./-]+" s) s (str "'" (str/replace s "'" "'\\''") "'")))

(defn pwd "The working directory." [] (str (fs/cwd)))

(defn sh
  "Run CMD with bash and an empty stdin. Returns {:exit :out :err}. With ARGS, CMD and ARGS are one argv, each word
  quoted for bash. A command that outlasts the evaluation's budget keeps running as a job, and the result is
  {:exit nil :timeout true :job id :out :err} with the output so far."
  [cmd & args]
  (let [cmd (if (seq args) (str/join " " (map (comp shell-quote str) (cons cmd args))) cmd)
        end (+ (System/currentTimeMillis) (budget-ms))
        id (job cmd :split-err? true :foreground-until (+ end deadline-margin-ms))
        pid (job-file id ".pid")
        output (fn [] {:out (slurp-if (job-file id ".log")) :err (slurp-if (job-file id ".err"))})]
    (swap! live-sh conj pid)
    (try
      (loop [pause 2]
        (if-let [exit (job-exit id)]
          (let [result (assoc (output) :exit exit)]
            (doseq [suffix job-suffixes] (fs/delete-if-exists (job-file id suffix)))
            (retire-marker! (job-file id ".waiting"))
            result)
          (if (>= (System/currentTimeMillis) end)
            (do (fs/delete-if-exists (job-file id ".waiting"))
                (assoc (output) :exit nil :timeout true :job id))
            (do (Thread/sleep pause) (recur (min 100 (* 2 pause)))))))
      (finally (swap! live-sh disj pid)))))

(defn malm-hole
  "Run desktop/bin/malm-hole with ARGS (FILE [--fn FN] [--args '[..]'] [--fill EXPR] [--hole ID] [--edn]) and
  return {:exit :out :err}."
  [& args]
  (apply sh "/home/engstrand/guix/desktop/bin/malm-hole" (map str args)))

(defn $
  "Run sh and print what it returned: stdout, then stderr, the exit code when it is nonzero, and the job id when
  the command outlasted the budget. Returns nil."
  [cmd & args]
  (let [{:keys [out err exit timeout job]} (apply sh cmd args)]
    (when (seq out) (print out) (when-not (str/ends-with? out "\n") (println)))
    (when (seq err) (println "stderr:") (print err) (when-not (str/ends-with? err "\n") (println)))
    (cond timeout (println (str "[still running as job " job "; (job-wait " (pr-str job) ")]"))
          (not (zero? exit)) (println (str "[exit " exit "]")))
    (flush)))

(defn- plural [n one many] (str n " " (if (= 1 n) one many)))

(defn- glob? [s] (boolean (re-find #"[*?\[{]" (str s))))

(defn- glob-parts
  [g]
  (let [segs (str/split g #"/" -1)
        lit (take-while (complement glob?) (butlast segs))
        base (str/join "/" lit)]
    [(cond (= [""] lit) "/" (seq lit) base :else ".")
     (str "/" (str/join "/" (drop (count lit) segs)))]))

(defn- rg-in
  [dir argv]
  (let [r (sh (str (when (not= dir ".") (str "cd " (shell-quote dir) " && "))
                   (str/join " " (map shell-quote (cons "rg" argv)))))
        prefix (if (= dir ".") "" (str (str/replace dir #"/$" "") "/"))]
    (assoc r :lines (vec (for [l (str/split-lines (:out r)) :when (seq l)]
                           (if (= "--" l) l (str prefix (str/replace l #"^\./" ""))))))))

(defn- print-capped
  [lines total max hint]
  (loop [[l & more :as ls] lines shown 0 chars 0]
    (if (and (seq ls) (< shown max) (< (+ chars (count l)) 6000))
      (do (println l) (recur more (inc shown) (+ chars 1 (count l))))
      (when (< shown total) (println (str "[" (- total shown) " more; " hint "]"))))))

(defn grep
  "Search file contents for the rg regex PATTERN and print `path:line:text` hits, capped. ARGS are files,
  directories or shell-style globs (default `.`), then an optional map {:context n :files true :fixed true :max n}."
  [pattern & args]
  (let [[opts paths] (if (map? (last args)) [(last args) (butlast args)] [{} args])
        {:keys [context files fixed max] :or {max 100}} opts
        flags (concat ["--no-heading" "--with-filename" "--line-number" "--color" "never" "--smart-case" "--sort" "path"
                       "--max-columns" "300" "--max-columns-preview"]
                      (when files ["--files-with-matches"])
                      (when fixed ["--fixed-strings"])
                      (when context ["--context" (str context)]))
        plain (remove glob? paths)
        globs (filter glob? paths)
        missing (vec (remove fs/exists? plain))
        present (vec (filter fs/exists? plain))
        _ (when (and (seq paths) (empty? present) (empty? globs))
            (throw (ex-info (str "grep: not found: " (str/join ", " missing)) {:pattern pattern :paths paths})))
        runs (concat (when (or (seq present) (empty? paths))
                       [["." (concat flags ["-e" pattern "--"] (or (seq present) ["."]))]])
                     (for [g globs :let [[base gl] (glob-parts g)] :when (fs/exists? base)]
                       [base (concat flags ["--glob" gl "-e" pattern "--" "."])]))
        results (mapv (fn [[dir argv]] (rg-in dir argv)) runs)
        lines (vec (mapcat :lines results))
        hits (if files lines (keep #(second (re-find #"^(.+?):\d+:" %)) lines))]
    (when-let [bad (first (filter #(and (= 2 (:exit %)) (empty? (:lines %))) results))]
      (throw (ex-info (str "grep: " (str/trim (:err bad)) "\nEscape regex characters, or pass {:fixed true} to match the text literally.")
                      {:pattern pattern :paths paths})))
    (if (empty? lines)
      (println (str "No matches for " (pr-str pattern) " in " (str/join " " (or (seq paths) ["."]))
                    (when (str/includes? pattern "\\|") ". rg writes alternation as a|b, not a\\|b.")))
      (do (println (if files (plural (count hits) "file" "files") (str (plural (count hits) "match" "matches") " in " (plural (count (distinct hits)) "file" "files"))))
          (print-capped lines (count lines) max "narrow the pattern or paths, or pass {:max n}")))
    (when (seq missing)
      (println (str "stderr: not found (skipped): " (str/join ", " missing))))
    (doseq [r results :when (seq (:err r))] (println (str "stderr: " (first (str/split-lines (:err r))))))
    (flush)))

(defn- file-note [f]
  (let [n (fs/size f)]
    (if (> n 1000000)
      (format "%.1f MB" (/ n 1e6))
      (let [bs (fs/read-all-bytes f)]
        (if (binary? f bs)
          (plural n "byte" "bytes")
          (plural (line-count (String. ^bytes bs "UTF-8")) "line" "lines"))))))

(defn ls
  "Print each PATH (default `.`): a directory's entries one level deep, the files matching a shell-style glob
  (gitignored files left out), or a file, each with its line count. Capped at 200 entries per path."
  [& paths]
  (apply boundary/paths! "list" (or (seq paths) ["."]))
  (doseq [p (or (seq paths) ["."])]
    (let [[names render]
          (cond (glob? p)
                (let [[base g] (glob-parts p)]
                  [(sort (:lines (rg-in base ["--files" "--color" "never" "--glob" g "."]))) #(str % "  (" (file-note %) ")")])
                (fs/directory? p)
                [(sort-by (juxt (complement fs/directory?) #(str (fs/file-name %)))
                          (remove #(str/starts-with? (str (fs/file-name %)) ".") (fs/list-dir p)))
                 #(let [n (str (fs/file-name %))]
                    (if (fs/directory? %) (str n "/  (" (plural (count (fs/list-dir %)) "entry" "entries") ")") (str n "  (" (file-note %) ")")))]
                (fs/exists? p) [[p] #(str % "  (" (file-note %) ")")]
                :else (throw (ex-info (str "Not found: " p (some->> (nearby-path p) (format ". Did you mean `%s`?"))) {})))]
      (when (next paths) (println (str p ":")))
      (if (empty? names) (println "(none)") (print-capped (map render names) (count names) 200 "pass a narrower path or glob"))))
  (flush))

(defn jobs
  "Every job of this conversation, newest first, without output."
  []
  (let [d (jobs-dir)]
    (if-not (fs/exists? d)
      []
      (->> (fs/glob d "*.cmd") (map #(str/replace (str (fs/file-name %)) #"\.cmd$" ""))
           (sort-by #(parse-long (first (str/split % #"-")))) reverse
           (mapv #(dissoc (job-status % :lines 0) :tail))))))

(def shot-dir "/tmp/varv-shots")

(def ^:private shot-lock-wait-s
  "Seconds shot waits for the machine-wide heavy-job slot before giving up."
  300)

(defn shot
  "Headless screenshot of URL (default localhost:8787) with flatpak Chrome. Waits WAIT ms of virtual time for JS.
  Returns the png path."
  ([] (shot "http://localhost:8787/"))
  ([url & {:keys [w h name wait] :or {w 1280 h 900 wait 8000}}]
   (fs/create-dirs shot-dir)
   (let [out (str shot-dir "/" (or name (str "shot-" w "x" h "-" (System/currentTimeMillis))) ".png")
         _ (fs/delete-if-exists out)
         profile (str (fs/create-temp-dir {:prefix "varv-chrome-"}))
         limit (min 60000 (budget-ms))
         already-held? (some? (or (System/getenv "VARV_HEAVY_SLOT") (System/getenv "VARV_LIGHT_SLOT")))
         wait-budget-ms (if already-held? limit (+ (* shot-lock-wait-s 1000) limit))
         now (System/currentTimeMillis)
         before @eval-deadline
         move? (and (not already-held?) (deadline-file) before (> before now))
         ;; Chrome's sandbox sees only what flatpak grants, so a file:// page needs its directory shared read-only.
         target (when (str/starts-with? url "file:")
                  (let [f (java.net.URLDecoder/decode (str/replace (.getRawPath (java.net.URI. url)) "+" "%2B") "UTF-8")] (str (if (fs/directory? f) f (fs/parent f)))))
         argv ["flatpak" "run" (str "--filesystem=" shot-dir) (str "--filesystem=" profile)
               (when target (str "--filesystem=" target ":ro")) "com.google.Chrome"
               "--headless=new" "--disable-gpu" "--no-first-run" "--hide-scrollbars"
               (str "--user-data-dir=" profile) (str "--virtual-time-budget=" wait)
               (str "--screenshot=" out) (str "--window-size=" w "," h) url]
         inner (str "timeout " (max 1 (quot (+ limit 999) 1000)) " " (str/join " " (map shell-quote (remove nil? argv))))
         err-file (str profile ".err")
         _ (when move? (move-deadline! (max before (+ now wait-budget-ms deadline-margin-ms))))
         proc (p/process {:out :discard :err (fs/file err-file)}
                         "bash" "-c" (heavy-command inner :timeout-s shot-lock-wait-s))
         r (try (deref proc wait-budget-ms nil)
                (finally ((requiring-resolve 'varv.repl/kill-tree!) proc)
                         (p/shell {:continue true :out :discard :err :discard} "pkill" "-KILL" "-f" profile)
                         (fs/delete-tree profile)
                         (when move? (move-deadline! (max before (+ (System/currentTimeMillis) deadline-margin-ms))))))
         err (str/join "\n" (take-last 5 (str/split-lines (str (when (fs/exists? err-file) (slurp err-file))))))]
     (fs/delete-if-exists err-file)
     (cond (fs/exists? out) out
           (or (nil? r) (= 124 (:exit r))) (throw (ex-info (str "screenshot of " url " timed out after " limit " ms") {}))
           :else (throw (ex-info (str "screenshot of " url " failed, exit " (:exit r) (when (seq err) (str ":\n" err))) {}))))))

(defn explainer!
  "Write an explanation or interactive HTML widget for the person to PATH as one
  self-contained HTML page with the shared explainer style and return PATH.
  OPTS: :title, :description, :thread (such as \"T12\", which lists it in the
  phone's Docs), :kind (\"guide\"|\"explainer\"|\"design\"|\"widget\"), :status,
  :body (the HTML under the title, with inline SVG or window.varv widget script)
  and :style (extra CSS). Default destination for thread reports/widgets is the
  workflow evidence/ dir or /tmp/, not ~/guix/docs/."
  [path {:keys [title description] :as opts}]
  (when (or (str/blank? title) (str/blank? description))
    (throw (ex-info "explainer! needs a :title and a :description" {})))
  (fs/create-dirs (fs/parent (fs/absolutize path)))
  (spit (str path) (explainer/page opts))
  (str (fs/absolutize path)))

(defn doc-state
  "Read the shared JSON state of a dual-way HTML doc/widget at PATH.
  Returns {:path :version :state :updated-at}."
  [path]
  (docs/state (str (fs/absolutize path))))

(defn doc-set-state!
  "Persist NEXT-STATE (<= 1 MiB JSON) for the dual-way HTML doc/widget at PATH.
  Pass {:expected-version n} for optimistic concurrency. Returns the new state map."
  ([path next-state] (docs/set-state! (str (fs/absolutize path)) next-state))
  ([path next-state opts] (docs/set-state! (str (fs/absolutize path)) next-state opts)))

(defn image!
  "Make images with varv.image on the ChatGPT subscription and return {:dir :images :gallery :org :estimate-usd}.
  OPTS as for varv.image/generate!: :n :size :quality :format :background, :images (paths to edit), :mask (inpaint),
  :thread (lists the gallery in the phone's Docs) and :confirmed. Read the image-gen skill first."
  [prompt & {:as opts}]
  ((requiring-resolve 'varv.image/generate!) (assoc opts :prompt prompt)))

(defn look
  "Have a Claude delegate view the png PATHS and answer QUESTION in text."
  [question & paths]
  (when-let [bad (seq (remove #(and (string? %) (fs/exists? %)) paths))]
    (throw (ex-info (str "look needs existing png paths; not found: " (str/join ", " (map pr-str bad))) {})))
  (:reply (delegate (str "Use the Read tool to view these screenshots of a web app: " (str/join ", " paths)
                         "\n\n" question
                         "\nBe concrete: layout, spacing, alignment, typography, colors, overflow. Under 250 words."))))
