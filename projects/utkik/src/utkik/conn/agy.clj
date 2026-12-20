(ns utkik.conn.agy
  "The :agy connector: Antigravity CLI sessions in utkik, through documented
  surfaces only. bin/utkik-agy-hook (utkik.conn.agy-hook) pushes live state
  from agy's hooks. A background poller lists recent sessions with `agy
  conversations list` and tails each one's transcript.jsonl from the byte
  offset it reached last, for the title, the latest assistant text and whether
  a turn is running. Outbound, :open answers the session's jump descriptor.
  :send or :note pastes TEXT into the Kaj pane whose interactive agy owns the
  conversation, when the thread's jump names that pane's token; otherwise it
  runs `agy --conversation ID -p TEXT` in the background. A second writer on a live
  conversation loses turns (antigravity-cli #1884), so -p is only for
  conversations no live agy holds.

  Options (ctx :options :agy): :brain-dir (default brain-dir), :list-fn (fn []
  text of `agy conversations list`), :runner (fn [argv {:dir cwd}]) for agy
  -p, :proc-dir to find live agy processes in (/proc), :paster (fn [pane
  text] truthy when pasted) for Kaj, :interval-ms between polls (5000),
  :limit sessions kept (30)."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [utkik.connector :as connector])
  (:import [java.io RandomAccessFile]
           [java.time LocalDateTime ZoneId]
           [java.time.format DateTimeFormatter]))

(defn brain-dir
  "AGY_BRAIN_DIR, else ~/.gemini/antigravity-cli/brain."
  []
  (or (System/getenv "AGY_BRAIN_DIR")
      (str (fs/path (System/getProperty "user.home") ".gemini" "antigravity-cli" "brain"))))

(defn transcript-file [brain id]
  (str (fs/path brain id ".system_generated" "logs" "transcript.jsonl")))

(defn thread-id [id] (str "agy:" id))

(defn conversation-id [tid] (second (re-matches #"agy:(.+)" (str tid))))

(defn short-handle [id] (subs id 0 (min 8 (count id))))

(defn- clean-line [s n]
  (when-let [l (some->> (str/split-lines (str s)) (map str/trim) (remove str/blank?) first)]
    (if (> (count l) n) (str (subs l 0 (dec n)) "…") l)))

;; ---------------------------------------------------------------- listing

(def ^:private list-row
  #"^([0-9A-Za-z][0-9A-Za-z-]{7,63})\s+(\S+\s+\S+)\s+(\d{4}-\d{2}-\d{2} \d{2}:\d{2})\s+(\S+)\s+(.*?)\s*$")

(defn- local-iso [s]
  (try (str (.toInstant (.atZone (LocalDateTime/parse s (DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm"))
                                 (ZoneId/systemDefault))))
       (catch Exception _ nil)))

(defn parse-conversations
  "The sessions in TEXT, the output of `agy conversations list`, newest first,
  at most LIMIT: [{:id :modified :updated-at :status :title}], :title nil when
  agy has none yet. agy lists --sort age oldest first, so sorting is ours."
  [text limit]
  (->> (str/split-lines (str text))
       (keep #(re-matches list-row %))
       (map (fn [[_ id _size modified status title]]
              {:id id :modified modified :updated-at (local-iso modified) :status (keyword (str/lower-case status))
               :title (when-not (or (str/blank? title) (= "(untitled)" title)) title)}))
       (sort-by :modified #(compare %2 %1))
       (take (or limit 30))
       vec))

(defn list-conversations
  "The text `agy conversations list --sort age --limit 0` prints, or throws.
  --limit 0 because agy sorts oldest first: a limit would keep the oldest."
  []
  (let [proc (p/process {:out :string :err :string} "agy" "conversations" "list" "--sort" "age" "--limit" "0")
        r (deref proc 20000 nil)]
    (cond (nil? r) (do (p/destroy proc) (throw (ex-info "agy conversations list timed out" {})))
          (zero? (:exit r)) (:out r)
          :else (throw (ex-info (str "agy conversations list failed: " (:err r)) {})))))

;; ---------------------------------------------------------------- transcript

(defn read-new-lines
  "The complete lines FILE has after byte OFFSET: {:lines :offset :reset}.
  A trailing line without its newline waits for the next read. A file now
  shorter than OFFSET was replaced, so it is read again from 0 (:reset true)."
  [file offset]
  (with-open [raf (RandomAccessFile. (str file) "r")]
    (let [len (.length raf)
          reset (< len offset)
          start (if reset 0 offset)
          n (- len start)]
      (if (<= n 0)
        {:lines [] :offset start :reset reset}
        (let [buf (byte-array n)
              _ (.seek raf start)
              _ (.readFully raf buf)
              last-nl (loop [i (dec n)] (cond (neg? i) -1 (= 10 (aget buf i)) i :else (recur (dec i))))]
          (if (neg? last-nl)
            {:lines [] :offset start :reset reset}
            {:lines (str/split-lines (String. buf 0 (int (inc last-nl)) "UTF-8"))
             :offset (+ start last-nl 1)
             :reset reset}))))))

(defn user-text
  "The first clean line of a USER_INPUT's CONTENT: what is inside
  <USER_REQUEST> when it is there, with agy's other tagged blocks dropped."
  [content]
  (let [s (str content)
        req (second (re-find #"(?s)<USER_REQUEST>(.*?)</USER_REQUEST>" s))]
    (clean-line (or req (str/replace s #"(?s)<([A-Z_]+)>.*?</\1>" "")) 80)))

(defn fold-record
  "Summary S after transcript record R (a parsed JSON map):
  {:first-input :final :mid-turn :updated-at}."
  [s {:strs [type content tool_calls status created_at]}]
  (let [s (cond-> s created_at (assoc :updated-at created_at))]
    (case type
      "USER_INPUT" (cond-> (assoc s :mid-turn true)
                     (nil? (:first-input s)) (assoc :first-input (user-text content)))
      "PLANNER_RESPONSE" (cond-> (assoc s :mid-turn (boolean (or (seq tool_calls) (= "RUNNING" status))))
                           (not (str/blank? content)) (assoc :final (str/trim content)))
      ("GENERIC" "SYSTEM_MESSAGE") (assoc s :mid-turn true)
      s)))

(defn- parse-record [line]
  (try (let [r (json/parse-string line)] (when (map? r) r)) (catch Exception _ nil)))

(defn tail!
  "Reads what session ID's transcript gained since TAILS ({id {:offset
  :summary}}) last saw it, and returns TAILS with its new offset and summary."
  [tails brain id]
  (let [f (transcript-file brain id)
        {:keys [offset summary] :or {offset 0 summary {}}} (get tails id)]
    (if-not (fs/exists? f)
      tails
      (let [{:keys [lines offset reset]} (read-new-lines f offset)]
        (assoc tails id {:offset offset
                         :summary (reduce fold-record (if reset {} summary) (keep parse-record lines))})))))

(defn work-state
  "agy's idle status wins; otherwise a turn in progress is :working."
  [listing summary]
  (cond (= :idle (:status listing)) :idle
        (:mid-turn summary) :working
        :else :idle))

(defn thread-args
  "utkik :upsert-thread! args for session LISTING with transcript SUMMARY.
  The title prefers agy's own, then the first request."
  [{:keys [id title] :as listing} {:keys [final first-input] :as summary}]
  (cond-> {:id (thread-id id)
           :handle (short-handle id)
           :title (or title first-input (short-handle id))
           :work-state (work-state listing summary)
           :updated-at (or (:updated-at summary) (:updated-at listing))}
    final (assoc :preview (clean-line final 160) :final final :final-from "agy")))

;; ---------------------------------------------------------------- poller

(defn- log! [& xs] (binding [*out* *err*] (apply println "utkik agy:" xs)))

(defn poll-once!
  "One poll: list sessions, tail their transcripts and upsert what changed
  through CTX. STATE is an atom {:tails :sent}. Returns the sessions seen."
  [ctx opts state]
  (let [brain (or (:brain-dir opts) (brain-dir))
        convs (parse-conversations ((or (:list-fn opts) list-conversations)) (:limit opts 30))]
    (doseq [{:keys [id] :as c} convs]
      (swap! state update :tails tail! brain id)
      (let [args (thread-args c (get-in @state [:tails id :summary]))
            first-sight (not (contains? (:sent @state) id))
            ;; Only a session utkik has never seen gets a bare jump; the hook's has the cwd.
            new? (and first-sight (contains? ((:call ctx) :thread {:id (:id args)}) :error))
            args' (cond-> args new? (assoc :jump {:kind :agy :conversation id}))]
        (when (not= args (get-in @state [:sent id]))
          (let [r ((:call ctx) :upsert-thread! args')]
            (if (:error r)
              (log! "upsert of" id "refused:" (:message r))
              (swap! state assoc-in [:sent id] args))))))
    convs))

(defn start
  "Starts the poller. Returns its handle {:thread :stopped :state :status}."
  [ctx]
  (let [opts (get-in ctx [:options :agy])
        interval (or (:interval-ms opts) 5000)
        h {:stopped (atom false) :state (atom {:tails {} :sent {}}) :status (atom {:polls 0})}
        body (fn []
               (while (not @(:stopped h))
                 (try (poll-once! ctx opts (:state h))
                      (swap! (:status h) #(-> % (update :polls inc) (assoc :error nil)))
                      (catch Exception e
                        (when-not (:error @(:status h)) (log! "poll failed:" (ex-message e)))
                        (swap! (:status h) assoc :error (ex-message e))))
                 (let [deadline (+ (System/currentTimeMillis) interval)]
                   (while (and (not @(:stopped h)) (< (System/currentTimeMillis) deadline)) (Thread/sleep 50)))))
        t (doto (Thread. ^Runnable body "utkik-agy") (.setDaemon true) (.start))]
    (assoc h :thread t)))

(defn stop [{:keys [stopped ^Thread thread]}]
  (reset! stopped true)
  (when thread (.join thread 3000))
  nil)

;; ---------------------------------------------------------------- outbound

(defn run-agy!
  "Starts ARGV in the background in DIR (when it exists), its output dropped."
  [argv {:keys [dir]}]
  (p/process (cond-> {:out :write :out-file (fs/file "/dev/null") :err :write :err-file (fs/file "/dev/null")}
               (and dir (fs/directory? dir)) (assoc :dir dir))
             argv)
  nil)

(def ^:private print-flags #{"-p" "--print" "--prompt"})

(defn- flag-value
  "The value of the first flag in FLAGS in ARGV, as --flag V or --flag=V."
  [argv flags]
  (some (fn [[a b]]
          (or (when (flags a) b)
              (some #(when (str/starts-with? a (str % "=")) (subs a (inc (count %)))) flags)))
        (partition 2 1 (concat argv [nil]))))

(defn proc-owner
  "The live owner a process with ARGV and ENV (a map) is, or nil:
  {:conversation :token :pane} when it is an interactive agy (not -p) that
  resumed a conversation inside a Kaj pane."
  [argv env]
  (let [conv (flag-value argv #{"--conversation" "-r" "--resume"})
        pane (get env "KAJ_PANE")
        token (get env "OSC7577_TOKEN")]
    (when (and (= "agy" (some-> (first argv) fs/file-name str))
               (not (some #(or (print-flags %) (some (fn [f] (str/starts-with? % (str f "="))) print-flags)) argv))
               (not (str/blank? conv)) (not (str/blank? pane)) (not (str/blank? token)))
      {:conversation conv :token token :pane pane})))

(defn- nul-fields [f] (remove str/blank? (str/split (slurp f) #"\u0000")))

(defn live-owners
  "The live owners (proc-owner) among the processes under PROC-DIR."
  [proc-dir]
  (vec (for [d (try (fs/list-dir proc-dir) (catch Exception _ nil))
             :when (re-matches #"\d+" (str (fs/file-name d)))
             :let [o (try (proc-owner (vec (nul-fields (fs/file d "cmdline")))
                                      (into {} (keep #(let [[k v] (str/split % #"=" 2)] (when v [k v])))
                                            (nul-fields (fs/file d "environ"))))
                          (catch Exception _ nil))]
             :when o]
         o)))

(defn owner-pane
  "The Kaj pane of the live owner of conversation ID whose pane token is
  TOKEN, or nil. The token is the pane's own secret, so a reused pane id or
  another terminal's agy never matches."
  [owners id token]
  (when-not (str/blank? token)
    (some #(when (and (= id (:conversation %)) (= token (:token %))) (:pane %)) owners)))

(defn- b64 [^String s] (.encodeToString (java.util.Base64/getEncoder) (.getBytes s "UTF-8")))

(defn kaj-paste!
  "Pastes TEXT into Kaj pane PANE and presses Enter. Truthy when Kaj took both."
  [pane text]
  (let [ctl (fn [cmd data]
              (let [r (try (p/sh ["kaj" "ctl" cmd (str pane) (b64 data)]) (catch Exception _ nil))]
                (and r (zero? (:exit r)) (str/includes? (str (:out r)) "\"ok\":true"))))]
    (and (ctl "paste" text) (ctl "input" "\r"))))

(defn jump
  "The jump descriptor of session ID whose thread has jump J."
  [id j]
  (cond-> {:kind :agy :conversation id}
    (:cwd j) (assoc :cwd (:cwd j))
    (:kaj-token j) (assoc :kaj-token (:kaj-token j))))

(defn dispatch [ctx {:keys [action thread card text] :as decision}]
  (let [id (or (conversation-id thread) (throw (ex-info (str "not an agy thread: " thread) {:error :invalid})))
        opts (get-in ctx [:options :agy])
        j (jump id (or (:jump decision) (:jump (:ok ((:call ctx) :thread {:id thread})))))]
    (case action
      :open [{:command :upsert-thread! :args {:id thread :jump j}}]
      (:send :note)
      (if (str/blank? text)
        []
        (do (when-not (when-let [pane (owner-pane (live-owners (or (:proc-dir opts) "/proc")) id (:kaj-token j))]
                        ((or (:paster opts) kaj-paste!) pane text))
              ((or (:runner opts) run-agy!) ["agy" "--conversation" id "-p" text] {:dir (:cwd j)}))
            (cond-> [{:command :upsert-thread! :args {:id thread :work-state :working}}]
              card (conj {:command :resolve-card! :args {:thread thread :card (:short-id card) :state :resolved}}))))
      [])))

(connector/register! {:source :agy :start start :stop stop :dispatch dispatch})
