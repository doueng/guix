(ns utkik.acp
  "The Agent Client Protocol (ACP) as utkik speaks it to `agy acp`, as pure
  data and no I/O: NDJSON framing, JSON-RPC 2.0 messages, the table of
  requests waiting for an answer in either direction, the permission option
  an owner decision maps to, the session/update accumulator with its debounce,
  title stability, the routing of an owner's text, and the sweep of approval
  cards a dead agy process can no longer hear. utkik.conn.agy-acp does the
  I/O."
  (:require [cheshire.core :as json]
            [clojure.string :as str]))


(def max-frame
  "The longest line agy may send, in bytes. A longer one is a broken stream,
  and holding it would let one bad line take the daemon's memory."
  (* 16 1024 1024))

(def empty-framer {:chunks [] :size 0})

(defn- index-of ^long [^bytes buf b ^long from]
  (loop [i from]
    (cond (>= i (alength buf)) -1
          (= b (aget buf i)) i
          :else (recur (inc i)))))

(defn- line-of
  "The UTF-8 text of the bytes in CHUNKS then BUF[FROM, TO), without a
  trailing CR."
  [chunks ^bytes buf from to]
  (let [out (java.io.ByteArrayOutputStream.)]
    (doseq [^bytes c chunks] (.write out c 0 (alength c)))
    (.write out buf (int from) (int (- to from)))
    (let [s (String. (.toByteArray out) "UTF-8")]
      (if (str/ends-with? s "\r") (subs s 0 (dec (count s))) s))))

(defn feed
  "FRAMER after the bytes BUF: {:framer :lines :overflow}. :lines are the
  complete lines BUF finished, blank ones dropped. :overflow is true once a
  line passes CAP bytes (max-frame), and then :framer is nil: the stream
  cannot be resynchronised, so its reader restarts. A partial line is kept as
  chunks and joined once, so a long line costs its length, not its square."
  ([framer buf] (feed framer buf max-frame))
  ([{:keys [chunks size]} ^bytes buf cap]
   (loop [start 0 chunks chunks size size lines []]
     (let [nl (index-of buf 10 start)]
       (if (neg? nl)
         (let [n (- (alength buf) start)]
           (if (> (+ size n) cap)
             {:framer nil :lines lines :overflow true}
             {:framer {:chunks (if (pos? n) (conj chunks (java.util.Arrays/copyOfRange buf (int start) (alength buf))) chunks)
                       :size (+ size n)}
              :lines lines :overflow false}))
         (if (> (+ size (- nl start)) cap)
           {:framer nil :lines lines :overflow true}
           (let [l (line-of chunks buf start nl)]
             (recur (inc nl) [] 0 (cond-> lines (not (str/blank? l)) (conj l))))))))))


(def method-not-found -32601)
(def auth-required
  "agy answers this while it has no sign-in, and also to a session/* call
  sent before initialize settled."
  -32000)

(defn encode
  "MSG as one NDJSON line, its newline included."
  [msg]
  (str (json/generate-string (assoc msg :jsonrpc "2.0")) "\n"))

(defn request-msg [id method params] {:id id :method method :params (or params {})})
(defn notification-msg [method params] {:method method :params (or params {})})
(defn result-msg [id result] {:id id :result result})
(defn error-msg [id code message] {:id id :error {:code code :message message}})

(defn decode
  "LINE as {:kind :request|:notification|:response|:invalid :msg}. Keys are
  keywords. Anything but a JSON-RPC 2.0 object is :invalid."
  [line]
  (let [m (try (json/parse-string line true) (catch Exception _ ::bad))]
    {:msg (when (map? m) m)
     :kind (cond (not (and (map? m) (= "2.0" (:jsonrpc m)))) :invalid
                 (and (string? (:method m)) (contains? m :id)) :request
                 (string? (:method m)) :notification
                 (and (contains? m :id) (or (contains? m :result) (contains? m :error))) :response
                 :else :invalid)}))

(def client-capabilities
  "No fs and no terminal: agy then runs its own tools in its own sandbox, and
  utkik never acts on files for it."
  {:fs {:readTextFile false :writeTextFile false} :terminal false})

(defn initialize-params [version]
  {:protocolVersion 1 :clientCapabilities client-capabilities :clientInfo {:name "utkik" :version version}})

(defn inbound-route
  "What utkik does with a request agy sends it: :permission becomes an owner
  card; everything else (fs/*, terminal/*, anything new) is refused with
  method-not-found at once, so agy never waits on a client that cannot act."
  [method]
  (if (= "session/request_permission" method) :permission :unsupported))


(def max-inline
  "The largest file, in bytes, whose content utkik sends inside a prompt. A
  larger one goes as a link agy opens itself: base64 grows it by a third, and
  a prompt is one line of the stream."
  (* 8 1024 1024))

(def ^:private media-types
  {"png" "image/png" "jpg" "image/jpeg" "jpeg" "image/jpeg" "gif" "image/gif" "webp" "image/webp"
   "wav" "audio/wav" "mp3" "audio/mpeg" "ogg" "audio/ogg" "flac" "audio/flac" "m4a" "audio/mp4"})

(defn- utf-8
  "BUF as text, or nil when it is not UTF-8 or holds a NUL, as a binary file
  does."
  [^bytes buf]
  (try (let [s (str (.decode (.newDecoder java.nio.charset.StandardCharsets/UTF_8) (java.nio.ByteBuffer/wrap buf)))]
         (when-not (str/includes? s "\u0000") s))
       (catch java.nio.charset.CharacterCodingException _ nil)))

(defn- file-uri
  "The file URI of absolute PATH. By hand, as snabb's Path.toUri leaves spaces
  and # unescaped."
  [path]
  (str "file://" (str/join "/" (map #(str/replace (java.net.URLEncoder/encode ^String % "UTF-8") "+" "%20")
                                    (str/split path #"/" -1)))))

(defn content-block
  "The prompt block for the file at absolute PATH with content BUF (nil when it
  could not be read, or is past max-inline), for an agy with
  promptCapabilities CAPS: an image, audio or embedded text block when agy
  takes that kind, else a resource_link, which every ACP agent takes."
  [caps path buf]
  (let [uri (file-uri path)
        ext (some-> (re-find #"\.([^./]+)$" path) second str/lower-case)
        media (media-types ext)
        kind (some-> media (str/split #"/") first)
        text (when (and buf (nil? media) (:embeddedContext caps)) (utf-8 buf))]
    (cond (and buf media (get caps (keyword kind)))
          {:type kind :mimeType media :data (.encodeToString (java.util.Base64/getEncoder) buf)}
          text {:type "resource" :resource {:uri uri :mimeType "text/plain" :text text}}
          :else {:type "resource_link" :uri uri :name (last (str/split path #"/"))})))

(defn session-params
  "What session/new, session/load and session/fork take besides the session
  id: CWD, the absolute DIRS agy may work in as well, and SYSTEM-PROMPT, which
  agy appends to its own. agy does not keep the last across a close, so
  session/load gives it again."
  [{:keys [cwd dirs system-prompt]}]
  (cond-> {:cwd cwd :mcpServers []}
    (seq dirs) (assoc :additionalDirectories (vec dirs))
    (not (str/blank? system-prompt)) (assoc :_meta {:antigravity {:systemPrompt {:append system-prompt}}})))

(defn turn-usage
  "The tokens a session/prompt answer MSG says its turn took, or nil: agy
  1.6.1 has them under usage, earlier ones under _meta.turnUsage."
  [msg]
  (or (get-in msg [:result :usage]) (get-in msg [:result :_meta :turnUsage])))

(defn usage-tokens
  "The tokens of USAGE that count towards the budget: input agy had not
  cached, and output, which includes its thinking."
  [usage]
  (+ (long (or (:inputTokens usage) (:input_tokens usage) 0))
     (long (or (:outputTokens usage) (:output_tokens usage) 0))))

(def empty-rpc
  "The requests utkik sent and awaits ({id entry}), and the next id."
  {:next-id 1 :waiting {}})

(defn issue
  "RPC with a request for METHOD with PARAMS recorded under the next id, ENTRY
  kept for when it is answered: [rpc' msg]."
  [{:keys [next-id] :as rpc} method params entry]
  [(-> rpc (update :next-id inc) (assoc-in [:waiting next-id] (assoc entry :method method)))
   (request-msg next-id method params)])

(defn settle
  "RPC after response MSG: [rpc' entry], entry nil when nothing waited for its
  id (answered already, or never asked)."
  [rpc msg]
  (let [e (get-in rpc [:waiting (:id msg)])]
    [(update rpc :waiting dissoc (:id msg)) e]))

(defn settle-all
  "RPC with nothing waiting, and the entries that waited: what a dead process
  leaves, each to be told it will get no answer."
  [rpc]
  [(assoc rpc :waiting {}) (vec (vals (:waiting rpc)))])

(defn hold
  "TABLE of agy's requests that wait on the owner, with request MSG added."
  [table msg]
  (assoc table (:id msg) msg))

(defn answer-once
  "TABLE without request ID: [table' msg]. msg is nil when ID was answered
  already or never held, and then nothing may be sent: a second answer to one
  JSON-RPC id is a protocol error, and the first one already decided."
  [table id]
  [(dissoc table id) (get table id)])

(defn answer-session
  "TABLE without session SID's requests: [table' msgs]."
  [table sid]
  (let [hits (filter #(= sid (get-in % [:params :sessionId])) (vals table))]
    [(apply dissoc table (map :id hits)) (vec hits)]))


(defn permission-option
  "The option of OPTIONS (session/request_permission's) that owner DECISION
  picks, or nil: :approve picks allow_once and :dismiss reject_once. Nothing
  picks allow_always or reject_always: one tap on a card must not change what
  agy does next time."
  [decision options]
  (let [kind ({:approve "allow_once" :dismiss "reject_once"} decision)]
    (when kind (first (filter #(= kind (:kind %)) options)))))

(defn permission-outcome
  "The result for a session/request_permission whose options are OPTIONS,
  answered with owner DECISION (:approve, :dismiss, or :cancel for a turn the
  owner stopped or a process that went away). Without the option the
  decision names, the request is cancelled, which agy reads as no."
  [decision options]
  (if-let [o (permission-option decision options)]
    {:outcome {:outcome "selected" :optionId (:optionId o)}}
    {:outcome {:outcome "cancelled"}}))

(defn approved?
  "Whether OUTCOME (permission-outcome's) lets the tool run."
  [outcome options]
  (let [id (get-in outcome [:outcome :optionId])]
    (boolean (some #(and (= id (:optionId %)) (str/starts-with? (str (:kind %)) "allow")) options))))

(defn- clip-line [s n]
  (when-let [l (some->> (str/split-lines (str s)) (map str/trim) (remove str/blank?) first)]
    (if (> (count l) n) (str (subs l 0 (dec n)) "…") l)))

(defn permission-card
  "The :approval card for agy's session/request_permission MSG, heard from
  the agy process RUN-ID. :stale-meta names the process and the request, so
  the answer reaches that request only, and a card a later process cannot
  answer is found by its run id."
  [msg run-id]
  (let [{:keys [toolCall options]} (:params msg)
        title (or (clip-line (:title toolCall) 120) (clip-line (:kind toolCall) 120) "a tool call")
        once (permission-option :approve options)]
    {:kind :approval
     :text (str "agy asks to run: " title)
     :details (str/join "\n" (cond-> (mapv #(str "- " (:name %) " (" (:kind %) ")") options)
                                (nil? once) (conj "No allow-once option: approving answers no.")))
     :stale-meta {:acp-run-id run-id :acp-request (:id msg) :session (get-in msg [:params :sessionId])}}))


(defn card-request
  "The request among HELD (requests the agy process RUN-ID still waits on)
  that CARD stands for, or nil. Both the run id and the request id must
  match: a new process numbers its requests afresh, so a card from a dead
  one may carry the id of an unrelated live request."
  [card run-id held]
  (let [{:keys [acp-run-id acp-request]} (:stale-meta card)]
    (when (and acp-run-id (= acp-run-id run-id))
      (some #(when (= acp-request (:id %)) %) held))))

(defn sweep
  "The commands that dismiss every live card of THREADS (thread views with
  their live :cards) that an agy process other than LIVE-RUN-ID asked for:
  that process is gone, so nobody hears the answer. LIVE-RUN-ID nil sweeps
  every ACP card."
  [threads live-run-id]
  (vec (for [t threads
             c (:cards t)
             :let [rid (get-in c [:stale-meta :acp-run-id])]
             :when (and rid (not= rid live-run-id))]
         {:command :resolve-card! :args {:thread (:id t) :card (:short-id c) :state :dismissed}})))


(defn- text-of [content]
  (cond (string? content) content
        (map? content) (when (= "text" (:type content)) (:text content))
        (sequential? content) (apply str (keep text-of content))))

(defn begin-turn
  "A fresh accumulator for a turn starting at NOW-MS."
  [now-ms]
  {:text "" :dirty false :flushed-at now-ms :tool nil :tools [] :title nil})

(defn- add-tool [tools t]
  (let [tools (vec tools)]
    (if (= t (peek tools))
      tools
      (let [v (conj tools t)]
        (if (> (count v) 12) (subvec v (- (count v) 12)) v)))))

(defn fold-update
  "ACC after the session/update UPDATE (params :update). agent text
  accumulates; a tool call names what agy is doing; session_info_update may
  carry a title."
  [acc {:keys [sessionUpdate content title] :as u}]
  (case sessionUpdate
    "agent_message_chunk" (-> acc (update :text str (text-of content)) (assoc :tool nil :dirty true))
    ("tool_call" "tool_call_update") (if-let [t (clip-line (:title u) 120)]
                                       (-> acc (assoc :tool t :dirty true) (update :tools add-tool t))
                                       acc)
    "session_info_update" (cond-> acc (not (str/blank? title)) (assoc :title title :dirty true))
    acc))

(defn preview
  "What a thread row shows of ACC mid-turn: the last line of agy's text so
  far, else the tool it is running."
  [acc]
  (or (some-> (last (remove str/blank? (map str/trim (str/split-lines (:text acc))))) (clip-line 160))
      (some->> (:tool acc) (str "running: "))))

(defn live-output
  "The full Markdown output ACC has streamed so far for the detail pane,
  combining accumulated agent text with the active or recent tool calls; nil
  when nothing has arrived yet."
  [{:keys [text tool tools]}]
  (let [t (some-> text str/trim not-empty)]
    (cond
      (and t tool) (str t "\n\n> running: " tool)
      t t
      (seq tools) (str/join "\n" (map #(str "- running: " %) tools))
      tool (str "- running: " tool))))

(defn flush-plan
  "When ACC's news should reach the store at NOW-MS: {:flush true} at once,
  {:at ms} later, or nil with nothing new. At most one write per DEBOUNCE-MS
  keeps a streaming turn from writing an event per token."
  [acc now-ms debounce-ms]
  (when (:dirty acc)
    (let [due (+ (:flushed-at acc) debounce-ms)]
      (if (>= now-ms due) {:flush true} {:at due}))))

(defn flushed [acc now-ms] (assoc acc :dirty false :flushed-at now-ms))

(defn stable-title
  "The title a thread keeps when the source now says INCOMING: INCOMING
  replaces CURRENT only while CURRENT is blank or one of FALLBACKS (the short
  handle, the first request), never a title agy or the owner set, so rows do
  not change name while the owner scans them."
  [current fallbacks incoming]
  (if (and (not (str/blank? incoming))
           (or (str/blank? current) (contains? (set fallbacks) current)))
    incoming
    current))


(defn route
  "How owner text reaches session SID: :paste into the Kaj pane whose live
  agy holds it (and then ACP never loads it: two writers lose turns), else
  :steer a running ACP turn, else :prompt an attached session, else :load
  then prompt."
  [{:keys [kaj-pane attached turn]}]
  (cond kaj-pane :paste
        (and attached turn) :steer
        attached :prompt
        :else :load))

(defn backoff-ms
  "The wait before restart ATTEMPT (0 based): doubling from BASE-MS, at most
  MAX-MS."
  [attempt base-ms max-ms]
  (min max-ms (* base-ms (bit-shift-left 1 (min 30 (max 0 attempt))))))

(defn idle-sessions
  "The attached sessions of ATTACHED ({sid {:turn :last}}) with no turn
  running and nothing for IDLE-MS before NOW-MS: their per-session agy
  processes can go."
  [attached now-ms idle-ms]
  (vec (sort (for [[sid {:keys [turn last]}] attached
                   :when (and (nil? turn) (>= (- now-ms (or last 0)) idle-ms))]
               sid))))
