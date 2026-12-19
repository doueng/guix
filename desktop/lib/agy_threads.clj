(ns agy-threads
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import [java.time Instant]))

(def ^:private uuid-rx #"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

(defn default-data-dir []
  (or (not-empty (System/getenv "ANTIGRAVITY_APP_DATA_DIR"))
      (str (fs/home) "/.gemini/antigravity-cli")))

(defn transcript-path [data-dir conv-id]
  (str (fs/path data-dir "brain" conv-id ".system_generated" "logs" "transcript.jsonl")))

(defn full-transcript-path [data-dir conv-id]
  (let [full (str (fs/path data-dir "brain" conv-id ".system_generated" "logs" "transcript_full.jsonl"))
        compact (transcript-path data-dir conv-id)]
    (if (fs/exists? full) full compact)))

(defn annotation-title
  "Read the user-visible title from annotations/<id>.pbtxt, or nil."
  [data-dir conv-id]
  (let [p (str (fs/path data-dir "annotations" (str conv-id ".pbtxt")))]
    (when (fs/exists? p)
      (try
        (when-let [[_ raw] (re-find #"title:\s*\"((?:\\.|[^\"\\])*)\"" (slurp p))]
          (try (json/parse-string (str "\"" raw "\"")) (catch Exception _ raw)))
        (catch Exception _ nil)))))

(defn unquote-arg
  "Transcript tool_call args are often JSON-encoded strings like \"\\\"foo\\\"\". Decode cleanly."
  [v]
  (cond
    (nil? v) nil
    (not (string? v)) v
    :else
    (let [t (str/trim v)]
      (if (and (>= (count t) 2)
               (or (and (str/starts-with? t "\"") (str/ends-with? t "\""))
                   (and (str/starts-with? t "[") (str/ends-with? t "]"))
                   (and (str/starts-with? t "{") (str/ends-with? t "}"))))
        (try (json/parse-string t true) (catch Exception _ v))
        v))))

(defn parse-jsonl-lines
  "Parse JSONL string into step maps, safely skipping blank or half-written lines."
  [text]
  (into []
        (keep (fn [line]
                (let [s (str/trim line)]
                  (when-not (str/blank? s)
                    (try (json/parse-string s true) (catch Exception _ nil))))))
        (str/split-lines (or text ""))))

(defn read-transcript
  "Read and parse a conversation's transcript.jsonl, using an optional cache atom keyed by path."
  ([path] (read-transcript path nil))
  ([path cache-atom]
   (if-not (and path (fs/exists? path))
     []
     (let [sig [(fs/size path) (.toMillis (fs/last-modified-time path))]
           cached (when cache-atom (get @cache-atom path))]
       (if (and cached (= sig (:sig cached)))
         (:steps cached)
         (let [steps (try (parse-jsonl-lines (slurp path)) (catch Exception _ []))]
           (when cache-atom
             (swap! cache-atom assoc path {:sig sig :steps steps}))
           steps))))))

(defn extract-user-request
  "Extract the inner <USER_REQUEST>...</USER_REQUEST> text when present."
  [content]
  (let [s (str content)]
    (if-let [[_ inner] (re-find #"(?s)<USER_REQUEST>\s*(.*?)\s*</USER_REQUEST>" s)]
      (str/trim inner)
      (str/trim s))))

(defn extract-jj-workspace
  "Find an isolated .jj-workspaces/agy-<slug> name in workspace URIs or prompt text."
  [workspace-uris prompt]
  (let [haystack (str (str/join "\n" (or workspace-uris [])) "\n" (or prompt ""))]
    (second (re-find #"\.jj-workspaces/(agy-[A-Za-z0-9._-]+)" haystack))))

(defn subagent-handle
  "Compute the @handle used by agy CLI to message a subagent directly."
  [type-name role]
  (let [t (or (not-empty (str type-name)) "self")
        r (-> (or role "subagent")
              str/trim
              (str/replace #"\s+" "-"))]
    (str "@" t ":" r)))

(defn- parse-created-subagent [content]
  (when (and (string? content) (str/includes? content "Created the following subagent:"))
    (let [idx (str/index-of content "{")]
      (when idx
        (let [end (str/last-index-of content "}")]
          (when (and end (> end idx))
            (try (json/parse-string (subs content idx (inc end)) true)
                 (catch Exception _ nil))))))))

(defn- parse-active-list [content]
  (when (and (string? content) (str/includes? content "active subagent(s):"))
    (let [idx (str/index-of content "[")
          end (str/last-index-of content "]")]
      (when (and idx end (> end idx))
        (try (json/parse-string (subs content idx (inc end)) true)
             (catch Exception _ nil))))))

(defn- parse-system-sender [content]
  (when (string? content)
    (second (re-find #"\[Message\][^\n]*sender=([0-9a-f-]{8,64})" content))))

(defn extract-subagents
  "Extract dispatched subagents from a parent conversation's parsed steps.
  Returns a vector of subagent descriptor maps in spawn order."
  [steps]
  (let [acc
        (reduce
         (fn [{:keys [pending pending-list order by-id] :as st} step]
           (case (:type step)
             "PLANNER_RESPONSE"
             (reduce
              (fn [st2 tc]
                (case (:name tc)
                  "invoke_subagent"
                  (let [args (:args tc)
                        req {:role (unquote-arg (:Role args))
                             :type (or (unquote-arg (:TypeName args)) "self")
                             :prompt (unquote-arg (:Prompt args))
                             :workspace (or (unquote-arg (:Workspace args)) "inherit")
                             :model (unquote-arg (:Model args))
                             :invoked-at (:created_at step)}]
                    (update st2 :pending conj req))

                  "manage_subagents"
                  (let [args (:args tc)
                        action (unquote-arg (:Action args))
                        cids (unquote-arg (:ConversationIds args))]
                    (cond
                      (= action "list")
                      (update st2 :pending-list inc)
                      (= action "kill_all")
                      (update st2 :by-id
                              #(into {} (map (fn [[id m]] [id (assoc m :killed? true)])) %))
                      (and (= action "kill") (sequential? cids))
                      (reduce (fn [s cid]
                                (if (contains? (:by-id s) cid)
                                  (assoc-in s [:by-id cid :killed?] true)
                                  s))
                              st2 cids)
                      :else st2))

                  st2))
              st
              (:tool_calls step))

             "GENERIC"
             (let [content (:content step)]
               (if-let [created (when (seq pending) (parse-created-subagent content))]
                 (let [cid (:conversationId created)
                       req (first pending)
                       rest-pending (subvec pending 1)
                       uris (:workspaceUris created)
                       role (or (:role req) (when cid (subs cid 0 (min 8 (count cid)))))
                       type-name (or (:type req) "self")
                       entry (merge {:id cid
                                     :role role
                                     :type type-name
                                     :prompt (:prompt req)
                                     :workspace (:workspace req)
                                     :workspace-uris uris
                                     :jj-workspace (extract-jj-workspace uris (:prompt req))
                                     :handle (subagent-handle type-name role)
                                     :created-at (or (:created_at step) (:invoked-at req))
                                     :killed? false}
                                    (when-let [u (:logAbsoluteUri created)]
                                      {:log-uri u}))]
                   (if cid
                     (-> st
                         (assoc :pending rest-pending)
                         (update :order (fn [o] (if (contains? by-id cid) o (conj o cid))))
                         (update-in [:by-id cid] #(merge % entry)))
                     st))
                 (if-let [listed (when (pos? pending-list) (parse-active-list content))]
                   (reduce
                    (fn [s item]
                      (let [cid (:conversationId item)
                            role (:role item)
                            t (:type item)]
                        (if cid
                          (-> s
                              (update :order (fn [o] (if (contains? (:by-id s) cid) o (conj o cid))))
                              (update-in [:by-id cid]
                                         (fn [prev]
                                           (let [r (or (:role prev) role (subs cid 0 (min 8 (count cid))))
                                                 tp (or (:type prev) t "self")]
                                             (merge {:id cid
                                                     :role r
                                                     :type tp
                                                     :handle (subagent-handle tp r)
                                                     :killed? false}
                                                    prev
                                                    (when-let [tr (:transcript item)] {:log-uri tr})
                                                    (when-let [d (:stateDetail item)] {:last-listed-detail d}))))))
                          s)))
                    (update st :pending-list dec)
                    listed)
                   st)))

             "SYSTEM_MESSAGE"
             (if-let [sender (parse-system-sender (:content step))]
               (if (contains? by-id sender)
                 (assoc-in st [:by-id sender :last-report-at] (:created_at step))
                 st)
               st)

             st))
         {:pending [] :pending-list 0 :order [] :by-id {}}
         steps)]
    (mapv (:by-id acc) (:order acc))))

(defn first-meaningful-line [text]
  (when (string? text)
    (some (fn [line]
            (let [t (str/trim line)]
              (when (and (not (str/blank? t))
                         (not (str/starts-with? t "Created At:"))
                         (not (str/starts-with? t "Completed At:"))
                         (not (str/starts-with? t "<SYSTEM_MESSAGE>"))
                         (not (str/starts-with? t "The following is a <SYSTEM_MESSAGE>")))
                t)))
          (str/split-lines text))))

(defn compact-tool-call
  "Format a single tool call map as a concise one-line summary."
  [{:keys [name args]}]
  (let [a (fn [k] (unquote-arg (get args k)))
        detail (case name
                 "read_file" (a :Path)
                 "write_file" (a :Path)
                 "edit_file" (a :Path)
                 "run_command" (or (a :toolSummary) (a :CommandLine))
                 "invoke_subagent" (str (a :Role) " (" (or (a :TypeName) "self") ")")
                 "send_message" (str "-> " (some-> (a :Recipient) (as-> s (subs s 0 (min 8 (count s))))))
                 "manage_subagents" (a :Action)
                 "search_web" (a :query)
                 (some (fn [[_ v]]
                         (let [u (unquote-arg v)]
                           (when (and (string? u) (not (str/blank? u))) u)))
                       args))]
    (if (and detail (not (str/blank? (str detail))))
      (str name " " (str/replace (str detail) #"\s+" " "))
      (str name))))

(defn derive-thread-state
  "Derive {:state :activity :step-count :last-step-at :model} from a thread's steps."
  [steps {:keys [killed?]}]
  (let [n (count steps)
        last-step (peek (vec steps))
        last-model (some :model (rseq (vec steps)))
        last-at (:created_at last-step)]
    (cond
      killed?
      {:state :killed :activity "killed" :step-count n :last-step-at last-at :model last-model}

      (zero? n)
      {:state :starting :activity "starting..." :step-count 0 :last-step-at nil :model nil}

      (= "ERROR" (:status last-step))
      {:state :error
       :activity (or (first-meaningful-line (:content last-step)) "error")
       :step-count n :last-step-at last-at :model last-model}

      (and (= "PLANNER_RESPONSE" (:type last-step))
           (= "DONE" (:status last-step))
           (empty? (:tool_calls last-step)))
      {:state :idle
       :activity (or (first-meaningful-line (:content last-step)) "idle")
       :step-count n :last-step-at last-at :model last-model}

      (= "PLANNER_RESPONSE" (:type last-step))
      {:state :running
       :activity (if (seq (:tool_calls last-step))
                   (str/join ", " (map compact-tool-call (:tool_calls last-step)))
                   "thinking...")
       :step-count n :last-step-at last-at :model last-model}

      (= "GENERIC" (:type last-step))
      {:state :running
       :activity (or (when-let [prev (second (rseq (vec steps)))]
                       (when (seq (:tool_calls prev))
                         (str "after " (compact-tool-call (first (:tool_calls prev))))))
                     "processing tool output...")
       :step-count n :last-step-at last-at :model last-model}

      :else
      {:state :running
       :activity "thinking..."
       :step-count n :last-step-at last-at :model last-model})))

(defn- parse-iso-ms [s]
  (when (string? s)
    (try (.toEpochMilli (Instant/parse s)) (catch Exception _ nil))))

(defn format-age [iso-or-ms now-ms]
  (let [t (if (number? iso-or-ms) iso-or-ms (parse-iso-ms iso-or-ms))]
    (if-not t
      "-"
      (let [sec (max 0 (quot (- now-ms t) 1000))]
        (cond
          (< sec 60) (str sec "s")
          (< sec 3600) (str (quot sec 60) "m")
          (< sec 86400) (str (quot sec 3600) "h")
          :else (str (quot sec 86400) "d"))))))

(defn short-time [iso]
  (if (and (string? iso) (>= (count iso) 19))
    (subs iso 11 19)
    "--:--:--"))

(defn list-brain-conversations
  "Discover conversation directories under data-dir/brain sorted newest transcript first."
  [data-dir limit]
  (let [brain (fs/path data-dir "brain")]
    (if-not (fs/directory? brain)
      []
      (->> (fs/list-dir brain)
           (keep (fn [dir]
                   (let [id (str (fs/file-name dir))
                         tp (transcript-path data-dir id)]
                     (when (and (re-matches uuid-rx id) (fs/exists? tp))
                       {:id id
                        :transcript tp
                        :mtime-ms (.toMillis (fs/last-modified-time tp))}))))
           (sort-by :mtime-ms >)
           (take (or limit 30))
           vec))))

(defn parent-title [data-dir conv-id steps]
  (or (annotation-title data-dir conv-id)
      (some (fn [s]
              (when (= "USER_INPUT" (:type s))
                (first-meaningful-line (extract-user-request (:content s)))))
            steps)
      (subs conv-id 0 (min 8 (count conv-id)))))

(defn load-session-tree
  "Load a parent conversation and all its dispatched subagent threads with live state."
  [data-dir parent-id cache-atom]
  (let [p-path (transcript-path data-dir parent-id)
        p-steps (read-transcript p-path cache-atom)
        p-state (derive-thread-state p-steps {:killed? false})
        raw-subs (extract-subagents p-steps)
        subs (mapv (fn [sub]
                     (let [c-path (transcript-path data-dir (:id sub))
                           c-steps (read-transcript c-path cache-atom)
                           c-state (derive-thread-state c-steps {:killed? (:killed? sub)})]
                       (merge sub c-state {:transcript c-path :parent? false})))
                   raw-subs)
        parent (merge {:id parent-id
                       :role (parent-title data-dir parent-id p-steps)
                       :type "manager"
                       :handle nil
                       :transcript p-path
                       :parent? true
                       :subagent-count (count subs)}
                      p-state)]
    {:parent parent
     :subagents subs
     :threads (into [parent] subs)}))

(defn discover-parents
  "Discover recent top-level parent conversations (excluding child subagents of those parents)."
  [data-dir cache-atom {:keys [limit] :or {limit 20}}]
  (let [convs (list-brain-conversations data-dir (* 3 limit))
        ;; Build child ID set from transcripts that call invoke_subagent
        loaded (mapv (fn [{:keys [id mtime-ms]}]
                       (let [tp (transcript-path data-dir id)
                             steps (read-transcript tp cache-atom)
                             subs (extract-subagents steps)]
                         {:id id :mtime-ms mtime-ms :steps steps :sub-ids (set (map :id subs))}))
                     convs)
        all-child-ids (into #{} (mapcat :sub-ids) loaded)]
    (->> loaded
         (remove #(contains? all-child-ids (:id %)))
         (take limit)
         (mapv (fn [{:keys [id mtime-ms steps sub-ids]}]
                 {:id id
                  :title (parent-title data-dir id steps)
                  :mtime-ms mtime-ms
                  :subagent-count (count sub-ids)
                  :state (:state (derive-thread-state steps {:killed? false}))})))))

(defn pick-default-parent
  "Pick the best parent conversation ID: explicit id, or most recently active parent
  (preferring one with subagents when multiple were active within the last 5 minutes)."
  [data-dir explicit-id cache-atom]
  (if explicit-id
    explicit-id
    (let [parents (discover-parents data-dir cache-atom {:limit 15})]
      (when (seq parents)
        (let [newest-ms (:mtime-ms (first parents))
              recent-with-subs (first (filter #(and (pos? (:subagent-count %))
                                                    (<= (- newest-ms (:mtime-ms %)) 300000))
                                              parents))]
          (:id (or recent-with-subs (first parents))))))))

;; ---------------------------------------------------------------------------
;; Timeline formatting & wrapping (plain text -> ANSI styled lines)
;; ---------------------------------------------------------------------------

(defn clip
  "Truncate plain text to at most width chars (adding ellipsis when clipped)."
  [s width]
  (let [s (str/replace (str s) #"[\r\n\t]+" " ")]
    (cond
      (<= width 0) ""
      (<= (count s) width) s
      (<= width 3) (subs s 0 width)
      :else (str (subs s 0 (dec width)) "…"))))

(defn wrap-text
  "Hard/word wrap plain text lines to max width."
  [text width]
  (let [w (max 8 width)]
    (into []
          (mapcat (fn [raw-line]
                    (let [line (str/replace raw-line #"\t" "  ")]
                      (if (<= (count line) w)
                        [line]
                        (loop [rem line out []]
                          (if (<= (count rem) w)
                            (conj out rem)
                            (let [chunk (subs rem 0 w)
                                  sp (str/last-index-of chunk " ")
                                  cut (if (and sp (> sp (quot w 3))) sp w)
                                  head (str/trimr (subs rem 0 cut))
                                  tail (str/triml (subs rem cut))]
                              (recur tail (conj out head)))))))))
          (str/split-lines (or text "")))))

(def ^:private ansi-reset "\u001b[0m")
(def ^:private ansi-bold "\u001b[1m")
(def ^:private ansi-dim "\u001b[2m")
(def ^:private ansi-red "\u001b[31m")
(def ^:private ansi-green "\u001b[32m")
(def ^:private ansi-yellow "\u001b[33m")
(def ^:private ansi-blue "\u001b[34m")
(def ^:private ansi-magenta "\u001b[35m")
(def ^:private ansi-cyan "\u001b[36m")
(def ^:private ansi-rev "\u001b[7m")

(defn state-glyph [state]
  (case state
    :running ["●" ansi-green]
    :idle ["○" ansi-cyan]
    :starting ["◐" ansi-yellow]
    :error ["✕" ansi-red]
    :killed ["⊘" ansi-dim]
    ["?" ansi-dim]))

(defn- clean-tool-output [content]
  (->> (str/split-lines (or content ""))
       (remove #(or (str/starts-with? % "Created At:")
                    (str/starts-with? % "Completed At:")))
       (drop-while str/blank?)
       (take 6)
       (str/join "\n")))

(defn format-timeline
  "Convert parsed transcript steps into styled lines ready for viewport slicing.
  Each entry is {:plain string :styled string}."
  [steps {:keys [width show-thinking?] :or {width 80 show-thinking? false}}]
  (let [w (max 20 width)
        emit (fn [color prefix body]
               (let [p-len (count prefix)
                     body-w (max 10 (- w p-len))
                     lines (wrap-text body body-w)
                     pad (apply str (repeat p-len " "))]
                 (map-indexed
                  (fn [i ln]
                    (let [txt (clip (str (if (zero? i) prefix pad) ln) w)]
                      {:plain txt :styled (str color txt ansi-reset)}))
                  (if (seq lines) lines [""]))))]
    (vec
     (mapcat
      (fn [step]
        (let [ts (short-time (:created_at step))]
          (case (:type step)
            "USER_INPUT"
            (emit (str ansi-bold ansi-blue)
                  (str ts " USER  ")
                  (extract-user-request (:content step)))

            "SYSTEM_MESSAGE"
            (let [c (str (:content step))
                  sender (parse-system-sender c)
                  body (if sender
                         (let [idx (str/index-of c "\n")]
                           (str/trim (if idx (subs c (inc idx)) c)))
                         (or (first-meaningful-line c) "system message"))]
              (emit ansi-magenta
                    (str ts (if sender (str " MSG<- ") " SYS   "))
                    (if sender
                      (str (subs sender 0 (min 8 (count sender))) ": " body)
                      body)))

            "PLANNER_RESPONSE"
            (concat
             (when (and show-thinking? (not (str/blank? (str (:thinking step)))))
               (emit ansi-dim (str ts " THINK ") (clip (:thinking step) (* 3 w))))
             (mapcat (fn [tc]
                       (emit ansi-yellow
                             (str ts " TOOL  ")
                             (compact-tool-call tc)))
                     (:tool_calls step))
             (when-not (str/blank? (str (:content step)))
               (emit "" (str ts " AGENT ") (:content step))))

            "GENERIC"
            (let [out (clean-tool-output (:content step))
                  err? (= "ERROR" (:status step))]
              (when-not (str/blank? out)
                (emit (if err? ansi-red ansi-dim)
                      (str ts (if err? " ERR   " " OUT   "))
                      out)))

            nil)))
      steps))))

;; ---------------------------------------------------------------------------
;; Snapshot text & TUI frame rendering
;; ---------------------------------------------------------------------------

(defn render-snapshot-text
  "Render a plain-text summary of a session tree (for --once)."
  [{:keys [parent subagents]} now-ms]
  (let [lines (transient [])]
    (conj! lines (format "%s %s (%s)  [%d threads]"
                         (first (state-glyph (:state parent)))
                         (:role parent)
                         (subs (:id parent) 0 (min 8 (count (:id parent))))
                         (count subagents)))
    (if (empty? subagents)
      (conj! lines "  (no subagents dispatched yet)")
      (doseq [s subagents]
        (let [[g _] (state-glyph (:state s))
              ws (when (:jj-workspace s) (str " [" (:jj-workspace s) "]"))]
          (conj! lines (format "  %s %-26s %-8s %3d steps  %4s%s  %s"
                               g
                               (clip (:role s) 26)
                               (name (:state s))
                               (or (:step-count s) 0)
                               (format-age (:last-step-at s) now-ms)
                               (or ws "")
                               (clip (:activity s) 48))))))
    (str/join "\n" (persistent! lines))))

(defn- pad-right [s width]
  (let [n (count s)]
    (if (>= n width)
      (subs s 0 width)
      (str s (apply str (repeat (- width n) " "))))))

(defn- format-thread-row [t selected? focused? width now-ms]
  (let [[glyph gcolor] (state-glyph (:state t))
        prefix (if (:parent? t) "" "└ ")
        ws (when (:jj-workspace t) (str " [" (:jj-workspace t) "]"))
        age (format-age (:last-step-at t) now-ms)
        steps (str (or (:step-count t) 0) "s")
        right (str " " steps " " age)
        left-w (max 8 (- width (count right) 2))
        label (clip (str prefix (:role t) (or ws "")) left-w)
        body (str (pad-right label left-w) right)]
    (if selected?
      (str (if focused? ansi-rev ansi-bold) glyph " " body ansi-reset)
      (str gcolor glyph ansi-reset " " (if (:parent? t) (str ansi-bold body ansi-reset) body)))))

(defn render-frame
  "Render a complete ANSI terminal frame (pure function of UI state + data)."
  [{:keys [rows cols focus selected-idx scroll-offset follow? show-thinking?
           pinned? tree timeline now-ms status-msg kaj-pane]}]
  (let [rows (max 10 rows)
        cols (max 40 cols)
        threads (:threads tree)
        sel-idx (if (seq threads) (min (max 0 selected-idx) (dec (count threads))) 0)
        sel (get threads sel-idx)
        side-by-side? (>= cols 110)
        header-left (str " agy-threads"
                         (when pinned? " [pinned]")
                         (when kaj-pane (str " [kaj:" kaj-pane "]"))
                         " | " (count (:subagents tree)) " worker(s)")
        header-right (str (if follow? "FOLLOW " "SCROLL ")
                          (if show-thinking? "THINK " ""))
        header-plain (pad-right (clip (str header-left "  " header-right) cols) cols)
        footer-plain (pad-right
                      (clip (or status-msg
                                (str " j/k:select  Tab:focus  J/K:scroll  f:follow  t:think  p:pin  e:edit"
                                     (when kaj-pane "  m:msg")
                                     "  q:quit"))
                            cols)
                      cols)
        body-rows (- rows 2)
        total-tl (count timeline)
        slice-tl (fn [avail-rows]
                   (let [max-off (max 0 (- total-tl avail-rows))
                         off (if follow? max-off (min (max 0 scroll-offset) max-off))]
                     (subvec timeline off (min total-tl (+ off avail-rows)))))]
    (if side-by-side?
      (let [left-w (min 46 (max 34 (quot cols 3)))
            right-w (- cols left-w 1)
            sel-hdr (if sel
                      (clip (str " " (:role sel) " (" (name (:state sel)) ")"
                                 (when (:handle sel) (str "  " (:handle sel)))
                                 (when (:jj-workspace sel) (str "  [" (:jj-workspace sel) "]")))
                            right-w)
                      " (no thread)")
            tl-rows (max 1 (dec body-rows))
            visible-tl (slice-tl tl-rows)
            lines (for [r (range body-rows)]
                    (let [left-cell (if (< r (count threads))
                                      (format-thread-row (nth threads r) (= r sel-idx) (= focus :list) left-w now-ms)
                                      (apply str (repeat left-w " ")))
                          right-cell (if (zero? r)
                                       (str (if (= focus :log) ansi-rev ansi-bold) (pad-right sel-hdr right-w) ansi-reset)
                                       (if-let [entry (get visible-tl (dec r))]
                                         (:styled entry)
                                         ""))]
                      (str left-cell ansi-dim "│" ansi-reset right-cell)))]
        (str "\u001b[H\u001b[2J"
             ansi-bold ansi-cyan header-plain ansi-reset "\r\n"
             (str/join "\r\n" lines) "\r\n"
             ansi-dim footer-plain ansi-reset))
      ;; Stacked layout for narrow side panes
      (let [list-rows (min (max 4 (+ 2 (count threads))) (max 4 (quot (* body-rows 2) 5)))
            log-rows (max 2 (- body-rows list-rows 1))
            list-lines (for [r (range list-rows)]
                         (if (< r (count threads))
                           (format-thread-row (nth threads r) (= r sel-idx) (= focus :list) cols now-ms)
                           ""))
            sep-txt (if sel
                      (clip (str "─ " (:role sel) " [" (name (:state sel)) "]"
                                 (when (:handle sel) (str " " (:handle sel)))
                                 " ─ " (:activity sel))
                            cols)
                      "─ no thread selected ─")
            sep-line (str (if (= focus :log) ansi-cyan ansi-dim) (pad-right sep-txt cols) ansi-reset)
            visible-tl (slice-tl log-rows)
            log-lines (for [r (range log-rows)]
                        (if-let [entry (get visible-tl r)]
                          (:styled entry)
                          ""))]
        (str "\u001b[H\u001b[2J"
             ansi-bold ansi-cyan header-plain ansi-reset "\r\n"
             (str/join "\r\n" list-lines) "\r\n"
             sep-line "\r\n"
             (str/join "\r\n" log-lines) "\r\n"
             ansi-dim footer-plain ansi-reset)))))
