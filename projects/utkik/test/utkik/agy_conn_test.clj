(ns utkik.agy-conn-test
  "The agy connector on fixtures: a scripted fake `agy acp` over real pipes
  (fake_acp_server.clj) answering session/list from the model's listing, a
  temp brain dir whose transcript.jsonl grows between polls, a fixture /proc
  of live agy processes, a recording Kaj paster, and bin/utkik-agy-hook run
  as agy runs it. It never reads the live ~/.gemini or runs agy."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [utkik.client :as client]
            [utkik.conn.agy :as agy]
            [utkik.conn.agy-hook :as hook]
            [utkik.props :as props]
            [utkik.server :as server]
            [utkik.sqlite :as sq]))

(def root (-> (fs/path *file*) fs/absolutize fs/parent fs/parent fs/parent))

(def hook-bin (str (fs/path root "bin" "utkik-agy-hook")))

(def fake-server (str (fs/path root "test" "utkik" "fake_acp_server.clj")))

(defn fake-acp-opts
  "agy connector options that run the fake agy acp on state dir DIR, with no
  shared agy server and no quota to read."
  [dir]
  {:summaries-db (str (fs/path dir "summaries.db"))
   :acp-argv ["snabb" fake-server] :acp-env {"FAKE_ACP_DIR" dir} :backoff-base-ms 50 :backoff-max-ms 200
   ;; the fake is a snabb process: under heavy load it starts slower than the 10 s default
   :client-wait-ms 60000
   :server (constantly {:error :no-server}) :usage (constantly {:error :usage-failed :message "no agy here"})})

(defn fake-log
  "The messages the fake agy acp under DIR read, in order."
  [dir]
  (let [f (fs/file dir "log.ndjson")]
    (if (fs/exists? f)
      (mapv #(json/parse-string % true) (remove str/blank? (str/split-lines (slurp f))))
      [])))

(def id-a "af1f477c-71e2-46a8-ba49-a77883d3afcc")
(def id-b "635035fb-2301-464d-bd5d-0d2e4980f9cc")
(def id-old "ba4bf264-b8ac-42ff-82ca-ae9d136a9679")

(defn- temp-dir [prefix] (str (fs/create-temp-dir {:prefix prefix})))

(defn- transcript [brain id] (agy/transcript-file brain id))

(defmacro ^:private with-daemon [[ctx opts] & body]
  `(let [~ctx (server/start! (merge {:dir (temp-dir "utkik-agy-test")} ~opts))]
     (try ~@body (finally (server/stop! ~ctx)))))

(defn- req! [ctx command args] (client/request! (:dir ctx) command args))

(defn- thread [ctx id] (req! ctx :thread {:id id}))

(deftest user-request-stripping
  (is (= "Do a deep dive on the tests"
         (hook/user-text "<USER_REQUEST>\n\nDo a deep dive on the tests\nsecond line\n</USER_REQUEST>\n<ADDITIONAL_METADATA>\nx\n</ADDITIONAL_METADATA>")))
  (is (= "plain prompt" (hook/user-text "<USER_SETTINGS_CHANGE>\nmodel\n</USER_SETTINGS_CHANGE>\nplain prompt")))
  (is (nil? (hook/user-text "<USER_REQUEST>\n  \n</USER_REQUEST>"))))

(defn await!
  "Waits, without polling, until (PRED) holds after a change to atom REF, or
  MS pass. Returns whether it held."
  [ref ms pred]
  (let [p (promise)
        k (gensym "await")]
    (add-watch ref k (fn [_ _ _ _] (when (try (pred) (catch Exception _ false)) (deliver p true))))
    (try (or (try (pred) (catch Exception _ false)) (deref p ms false))
         (finally (remove-watch ref k)))))

;; ---------------------------------------------------------------- transcript model

(def ^:private base-instant (java.time.Instant/parse "2026-12-19T11:00:00Z"))

(defn- at [n] (str (.plusSeconds base-instant n)))

(defn- first-clean
  "The first non-blank trimmed line of S, cut to N characters with an ellipsis."
  [s n]
  (when-let [l (first (remove str/blank? (map str/trim (str/split-lines (str s)))))]
    (if (> (count l) n) (str (subs l 0 (dec n)) "…") l)))

(defn- record-json
  "The transcript line of generated record spec R at time N (nil for :junk)."
  [[kind a b] n]
  (case kind
    :user (json/generate-string
           {:type "USER_INPUT" :status "DONE" :created_at (at n)
            :content (if (= :tagged b)
                       (str "<USER_REQUEST>\n" a "\n</USER_REQUEST>\n<ADDITIONAL_METADATA>\nlocal time\n</ADDITIONAL_METADATA>")
                       (str "<USER_SETTINGS_CHANGE>\nmodel\n</USER_SETTINGS_CHANGE>\n" a))})
    :reply (json/generate-string (cond-> {:type "PLANNER_RESPONSE" :status (if (= :running b) "RUNNING" "DONE") :created_at (at n)}
                                   a (assoc :content a)
                                   (= :tools b) (assoc :tool_calls [{:name "run_command" :args {}}])))
    :generic (json/generate-string {:type "GENERIC" :created_at (at n)})
    :junk "{not json"))

(defn- model-summary
  "What a transcript of record specs RECS (the i-th written at time i) means,
  from the specs themselves: the first request's first line, the latest
  assistant text, whether a turn is under way, and the last time."
  [recs]
  (let [s (reduce (fn [s [i [kind a b]]]
                    (case kind
                      :user (cond-> (assoc s :mid-turn true :updated-at (at i))
                              (nil? (:first-input s)) (assoc :first-input (first-clean a 80)))
                      :reply (cond-> (assoc s :mid-turn (contains? #{:tools :running} b) :updated-at (at i))
                               (not (str/blank? a)) (assoc :final (str/trim a)))
                      :generic (assoc s :mid-turn true :updated-at (at i))
                      :junk s))
                  {} (map-indexed vector recs))]
    (into {} (remove (comp nil? val)) s)))

(defn- render
  "The bytes of RECS as transcript lines, and the byte offset after each line."
  [recs]
  (let [lines (map-indexed (fn [i r] (.getBytes (str (record-json r i) "\n") "UTF-8")) recs)]
    {:bytes (byte-array (mapcat seq lines))
     :ends (vec (reductions + (map alength lines)))}))

(def ^:private g-text
  (gen/frequency [[4 (gen/elements ["Plan the inbox" "Fix ✓ the tests" "  \nsecond line first" "Är det klart? 🚀" "✓✓ åäö 🚀🚀 ✓✓"])]
                  [1 (gen/elements ["" "   "])]
                  [1 (gen/fmap #(apply str (repeat (+ 75 %) "x")) (gen/choose 0 10))]]))

(def ^:private g-record
  (gen/frequency [[3 (gen/tuple (gen/return :user) g-text (gen/elements [:tagged :plain]))]
                  [4 (gen/tuple (gen/return :reply) (gen/one-of [(gen/return nil) g-text]) (gen/elements [:done :tools :running]))]
                  [1 (gen/return [:generic])]
                  [1 (gen/return [:junk])]]))

(defn- normal [summary] (into {} (remove (comp nil? val)) summary))

(defn- append-bytes! [file ^bytes bs from to]
  (with-open [o (java.io.FileOutputStream. (str file) true)] (.write o bs (int from) (int (- to from)))))

(defn- tailing-case
  "Writes RECS (and PARTIAL, a record left without its newline) in pieces cut
  at CUTS, tailing after each piece; then maybe replaces the file with the
  shorter REPLACEMENT. After every read the offset is the end of the last
  complete line and the summary is the model's for the complete lines."
  [recs partial cuts replacement]
  (let [brain (temp-dir "utkik-agy-brain")
        file (transcript brain id-a)
        {:keys [bytes ends]} (render (cond-> recs partial (conj partial)))
        ends (if partial (pop ends) ends)
        total (if partial (dec (alength ^bytes bytes)) (alength ^bytes bytes))
        positions (distinct (sort (conj (mapv #(mod % (inc total)) cuts) total)))
        check! (fn [tails written recs ends]
                 (let [complete (count (take-while #(<= % written) ends))
                       {:keys [offset summary]} (get tails id-a)]
                   (when-not (= [(if (pos? complete) (nth ends (dec complete)) 0) (model-summary (take complete recs))]
                                [offset (normal summary)])
                     (throw (ex-info "tail disagrees with the model"
                                     {:written written :offset offset :summary summary
                                      :expected (model-summary (take complete recs))})))))]
    (fs/create-dirs (fs/parent file))
    (spit file "")
    (let [tails (reduce (fn [tails [from to]]
                          (append-bytes! file bytes from to)
                          (when (and (< to total) (not (some #{to} ends))) (props/reached! :cut-mid-line))
                          (when (and (< to total) (= 0x80 (bit-and 0xC0 (aget ^bytes bytes to)))) (props/reached! :cut-mid-char))
                          (let [tails (agy/tail! tails brain id-a)]
                            (check! tails to recs ends)
                            tails))
                        {} (partition 2 1 (cons 0 positions)))]
      (when (some #{:junk} (map first recs)) (props/reached! :junk-line))
      (when replacement
        (let [{rb :bytes rends :ends} (render replacement)]
          (when (< (alength ^bytes rb) (get-in tails [id-a :offset]))
            (with-open [o (java.io.FileOutputStream. (str file) false)] (.write o ^bytes rb))
            (props/reached! :replaced)
            (check! (agy/tail! tails brain id-a) (alength ^bytes rb) replacement rends))))
      true)))

(deftest tailing-resumes-at-byte-offsets
  (props/check "agy transcript tailing" 150 #{:cut-mid-line :cut-mid-char :junk-line :replaced}
               (prop/for-all [recs (gen/vector g-record 0 12)
                              partial (gen/one-of [(gen/return nil) g-record])
                              cuts (gen/vector (gen/choose 0 4000) 0 16)
                              replacement (gen/one-of [(gen/return nil) (gen/vector g-record 0 2)])]
                 (tailing-case recs partial cuts replacement))))

(def ^:private ids [id-a id-b id-old])

(defn- u
  "COMMAND in the daemon CTX, in process: {:ok v} or {:error kw}."
  [ctx command args]
  (server/handle ctx {:token (:token ctx) :command command :args args}))

(defn- write-listing!
  "sessions.json for the fake agy acp: model sessions LISTED as session/list
  gives them."
  [dir listed]
  (spit (str (fs/path dir "sessions.json"))
        (json/generate-string (for [[id {:keys [title cwd modified]}] listed]
                                (cond-> {:sessionId id :updatedAt (at (* 60 modified))}
                                  title (assoc :title title)
                                  cwd (assoc :cwd cwd))))))

(defn- top
  "The model sessions a poll with LIMIT sees: the newest."
  [m limit]
  (set (take limit (map key (sort-by (comp - :modified val) (:listed m))))))

(def ^:private limit 2)

(def ^:private pane-of
  "Kaj gives each pane its own token, so the token names the pane."
  {"tok-4" "4" "tok-5" "5"})

(defn- proc-files
  "The cmdline and environ a process of model spec [FORM ID TOKEN] has."
  [[form id token]]
  (let [agy "/gnu/store/x-antigravity-cli/libexec/antigravity-cli/agy"
        argv (case form
               :conversation [agy "--conversation" id]
               :r= [agy "--model" "m" (str "-r=" id)]
               :resume [agy "--resume" id "--mode" "auto"]
               :print [agy "--conversation" id "-p" "hello"]
               :fresh [agy]
               :other ["/usr/bin/less" "--conversation" id])]
    {:cmdline (str (str/join "\u0000" argv) "\u0000")
     :environ (str (str/join "\u0000" (cond-> ["HOME=/home/me" "A=b=c"]
                                          token (conj (str "KAJ_PANE=" (pane-of token)) (str "OSC7577_TOKEN=" token))))
                   "\u0000")}))

(defn- model-owner
  "The pane a send to session ID pastes into, from the model's process specs:
  an interactive agy resumed on ID in the pane whose token ID's hook carried."
  [m id]
  (let [tok (get-in m [:token id])]
    (when (and tok (some (fn [[form pid tok']] (and (#{:conversation :r= :resume} form) (= id pid) (= tok tok')))
                         (vals (:procs m))))
      (pane-of tok))))

(defn- model-title
  "The title a poll leaves on session ID: agy's, else the first request,
  else the handle; but once a title that is none of those fallbacks stands,
  it stays."
  [m id s]
  (let [h (subs id 0 8)
        current (get-in m [:title id])
        candidate (or (get-in m [:listed id :title]) (:first-input s) h)]
    (if (or (nil? current) (#{id h (:first-input s)} current)) candidate current)))

(defn- check-polled!
  "Each session this poll saw (TOP) is a thread with the model's title, work
  state, final and jump; one seen before but now past the limit keeps its
  thread and jump, frozen; a session never seen nor hooked is no thread."
  [ctx m top]
  (doseq [id ids
          :let [tid (str "agy:" id)
                t (:ok (u ctx :thread {:id tid}))
                expected (when ((:seen m) id)
                           (cond-> {:handle (subs id 0 8) :jump (get-in m [:jump id])}
                             (top id) (assoc :title (get-in m [:title id])
                                             :work-state (get-in m [:work-state id])
                                             :final (get-in m [:final id]))))]]
    (cond expected
          (let [actual (select-keys t (keys expected))]
            (when-not (= (normal expected) (normal actual))
              (throw (ex-info (str tid " disagrees with the model") {:expected expected :actual actual :model m}))))
          (get-in m [:jump id]) nil
          t (throw (ex-info (str tid " exists though no poll saw it") {:thread t :model m})))))

(defn- polled
  "The model after a poll: each session it sees gets its title, its jump if
  it has none, and, unless ACP holds it, its work state, final and
  first-request title from the transcript."
  [m]
  (reduce (fn [m id]
            (let [s (model-summary (get-in m [:records id]))
                  attached (get-in m [:attached id])]
              (cond-> (-> m
                          (update :seen conj id)
                          (assoc-in [:title id] (model-title m id (cond-> s attached (dissoc :first-input))))
                          (update-in [:jump id] #(or % (cond-> {:kind :agy :conversation id}
                                                         (get-in m [:listed id :cwd]) (assoc :cwd (get-in m [:listed id :cwd]))))))
                (not attached) (update-in [:work-state id] #(cond (not (:mid-turn s)) :idle (= :waiting %) :waiting :else :working))
                (and (not attached) (:final s)) (assoc-in [:final id] (:final s)))))
          m (top m limit)))

(defn- acp-calls
  "The calls the fake agy acp under DIR took that change a conversation, as
  [op session text]."
  [dir]
  (vec (keep (fn [{:keys [method params]}]
               (let [sid (:sessionId params)
                     text (some->> (:prompt params) (keep :text) (str/join " "))]
                 (case method
                   "session/load" [:load sid]
                   "session/prompt" [:prompt sid text]
                   "_session/steering" [:steer sid text]
                   "session/cancel" [:cancel sid]
                   "session/close" [:close sid]
                   nil)))
             (fake-log dir))))

(defn- shown
  "What the inbox shows of the agy sessions, without when they last moved."
  [ctx]
  (vec (for [id ids]
         (select-keys (:ok (u ctx :thread {:id (str "agy:" id)}))
                      [:handle :title :project :work-state :preview :final :final-from :trouble :jump :meta]))))

(defn- poll-writes-only-news!
  "Polls, and fails if that wrote to the log though nothing an owner sees
  changed. Returns whether something did."
  [ctx h]
  (let [state #(vector (shown ctx) (:seq (:ok (u ctx :ping {}))))
        [before seq-before] (state)
        _ (agy/poll-once! h)
        [after seq-after] (state)]
    (when (and (= before after) (not= seq-before seq-after))
      (throw (ex-info "a poll wrote though nothing shown changed" {:shown after :wrote (- seq-after seq-before)})))
    (not= before after)))

(defn- poll-case
  "Runs generated agy-side events and owner actions against a fresh daemon
  whose agy connector talks to the fake agy acp (its listing the model's)
  and reads a fixture brain dir. Live agy processes are files in a fixture
  proc dir, and the Kaj paster records pastes, refusing them while Kaj is
  down. Each turn ACP starts runs until cancelled (HOLD), so the model knows
  every turn's state. After the run, the fake's log holds exactly the ACP
  calls the model expects, so ACP never loaded a conversation Kaj held."
  [commands]
  (let [brain (temp-dir "utkik-agy-brain")
        proc (temp-dir "utkik-agy-proc")
        fake (temp-dir "utkik-agy-fake")
        hook-run (temp-dir "utkik-hook-run")
        m (atom {:listed {} :records {} :token {} :procs {} :kaj-down false :seen #{} :n 0
                 :jump {} :title {} :work-state {} :final {} :attached {} :acp []})
        pastes (atom [])
        spawn! (fn [id [pid form token]]
                 (let [{:keys [cmdline environ]} (proc-files [form id token])]
                   (fs/create-dirs (fs/path proc (str pid)))
                   (spit (str (fs/path proc (str pid) "cmdline")) cmdline)
                   (spit (str (fs/path proc (str pid) "environ")) environ)
                   (swap! m assoc-in [:procs pid] [form id token])))
        append-record! (fn [id r]
                         (let [i (count (get-in @m [:records id]))
                               f (transcript brain id)]
                           (fs/create-dirs (fs/parent f))
                           (spit (str f) (str (record-json r i) "\n") :append true)
                           (swap! m update-in [:records id] (fnil conj []) r)))
        opts (merge (fake-acp-opts fake)
                    {:brain-dir brain :limit limit :proc-dir proc :background false
                     :paster (fn [pane text] (when-not (:kaj-down @m) (swap! pastes conj [pane text])))})
        _ (write-listing! fake {})
        dir (temp-dir "utkik-agy-test")
        start! #(server/start! {:dir dir :connectors [:agy] :connector-opts {:agy opts}})
        ctx (start!)
        h (get-in ctx [:connectors :agy])
        poll! (fn []
                (let [moved? (not= (:polled @m) (select-keys @m [:listed :records]))]
                  (when-not (poll-writes-only-news! ctx h)
                    (when (and moved? (:polled @m)) (props/reached! :moved-without-news))))
                (doseq [id (top @m limit)
                        :when (not (get-in @m [:attached id]))
                        :let [[was now] (map #(model-summary (get-in % [:records id])) [(:polled @m) @m])
                              state (get-in @m [:work-state id])]]
                  (when (and (= :waiting state) (:mid-turn now) (not (:mid-turn was))) (props/reached! :question-kept))
                  (when (and (= :working state) (:final now) (= (:final was) (:final now)) (not (:mid-turn was)) (not (:mid-turn now)))
                    (props/reached! :silent-turn-ended)))
                (swap! m #(assoc % :polled (select-keys % [:listed :records])))
                (when (some #(not ((top @m limit) %)) (keys (:listed @m))) (props/reached! :beyond-limit))
                (swap! m polled)
                (check-polled! ctx @m (top @m limit))
                (let [before (:seq (:ok (u ctx :ping {})))]
                  (agy/poll-once! h)
                  (when-not (= before (:seq (:ok (u ctx :ping {}))))
                    (throw (ex-info "a poll with nothing new wrote" {:model @m})))))]
    (try
      (doseq [[op id x y] commands
              :let [tid (str "agy:" id)
                    exists? #(:ok (u ctx :thread {:id tid}))]]
        (case op
          :list (do (swap! m #(-> % (update :n inc) (assoc-in [:listed id] {:title x :cwd y :modified (inc (:n %))})))
                    (write-listing! fake (:listed @m))
                    (when (and (nil? x) (seq (get-in @m [:records id]))) (props/reached! :title-from-request))
                    (when (and x (get-in @m [:title id]) (not= x (get-in @m [:title id]))
                               (not (#{id (subs id 0 8)} (get-in @m [:title id]))))
                      (props/reached! :title-kept)))
          :append (append-record! id x)
          :hook (do (u ctx :upsert-thread! {:id tid :jump (cond-> {:kind :agy :conversation id :cwd x} y (assoc :kaj-token y))})
                    (when-not (exists?) (throw (ex-info "hook made no thread" {})))
                    (swap! m #(cond-> (-> % (assoc-in [:jump id] (cond-> {:kind :agy :conversation id :cwd x} y (assoc :kaj-token y)))
                                          (assoc-in [:token id] y))
                                ;; a thread the hook makes is titled with its id
                                (nil? (get-in % [:title id])) (assoc-in [:title id] id)))
                    (when-not ((:seen @m) id) (props/reached! :hook-first)))
          :poll (poll!)
          ;; agy's hook for an ask_* tool, which only runs inside a turn. It
          ;; names no cwd, since :hook covers one that is not the listing's.
          :ask (when-not (get-in @m [:attached id])
                 (when-not (:mid-turn (model-summary (get-in @m [:records id])))
                   (append-record! id [:user "ask me first" :tagged]))
                 (let [token (get-in @m [:token id])]
                   (hook/run ["tool"] (java.io.StringReader. (json/generate-string {:conversationId id}))
                             {:dir dir :env (cond-> {"XDG_RUNTIME_DIR" hook-run} token (assoc "OSC7577_TOKEN" token)) :timeout-ms 5000})
                   (when-not (= :waiting (:work-state (exists?)))
                     (throw (ex-info "an asked question left its thread not waiting" {:thread (exists?)})))
                   (swap! m #(cond-> (-> % (assoc-in [:work-state id] :waiting)
                                         (assoc-in [:jump id] (cond-> {:kind :agy :conversation id} token (assoc :kaj-token token))))
                               (nil? (get-in % [:title id])) (assoc-in [:title id] id)))))
          :spawn (spawn! id x)
          ;; agy resumed in a Kaj pane, and its hook told utkik the pane's token
          :attach (let [[pid token] x
                        j {:kind :agy :conversation id :cwd "/tmp" :kaj-token token}]
                    (spawn! id [pid :conversation token])
                    (u ctx :upsert-thread! {:id tid :jump j})
                    (swap! m #(cond-> (-> % (assoc-in [:jump id] j) (assoc-in [:token id] token))
                                (nil? (get-in % [:title id])) (assoc-in [:title id] id))))
          :exit (do (fs/delete-tree (fs/path proc (str x)))
                    (swap! m update :procs dissoc x))
          :kaj (swap! m assoc :kaj-down x)
          :send (when (exists?)
                  (let [pastes-before (count @pastes)
                        owner (model-owner @m id)
                        text (str x " HOLD")
                        attached (get-in @m [:attached id])]
                    (u ctx :note! {:thread tid :text text})
                    (cond
                      (and owner (:kaj-down @m))
                      (do (when-not (and (= pastes-before (count @pastes)) (:trouble (exists?)))
                            (throw (ex-info "a send Kaj refused was not trouble, or went elsewhere" {:pastes @pastes :model @m})))
                          (props/reached! :kaj-down-refused))
                      owner
                      (do (when-not (= [owner text] (peek @pastes))
                            (throw (ex-info "a send to a live conversation did not paste into its pane"
                                            {:owner owner :pastes @pastes :model @m})))
                          ;; the live agy takes the paste as its next request
                          (append-record! id [:user text :tagged])
                          (props/reached! :pasted))
                      :else
                      (do (when-not (= pastes-before (count @pastes))
                            (throw (ex-info "a send ACP carries also pasted" {:pastes @pastes})))
                          (swap! m (fn [m] (-> m
                                               (update :acp into (if attached [[:steer id text]] [[:load id] [:prompt id text]]))
                                               (update-in [:attached id :steers] (fnil conj []) text)
                                               (assoc-in [:work-state id] :working))))
                          (props/reached! (if attached :steered :loaded))
                          (when (some (fn [[_ pid]] (= id pid)) (vals (:procs @m))) (props/reached! :unowned-live-process))))
                    (when-not (and owner (:kaj-down @m))
                      (when-not (= :working (:work-state (exists?)))
                        (throw (ex-info "a sent session is not working" {:thread (exists?)})))
                      (when owner (swap! m assoc-in [:work-state id] :working))
                      (props/reached! :sent))))
          :open (when (exists?)
                  (let [attached (get-in @m [:attached id])
                        j (:jump (:ok (u ctx :open! {:thread tid})))]
                    (when-not (= (get-in @m [:jump id]) j)
                      (throw (ex-info "open answered the wrong jump" {:expected (get-in @m [:jump id]) :jump j})))
                    (when attached
                      ;; the first steer opened the turn as its prompt; later ones joined it
                      (let [said (str/trim (apply str (map #(str " steered:" %) (rest (:steers attached)))))]
                        (swap! m #(cond-> (-> % (update :acp into [[:cancel id] [:close id]])
                                              (update :attached dissoc id)
                                              (assoc-in [:work-state id] :cancelled))
                                    (seq said) (assoc-in [:final id] said))))
                      (when-not (= :cancelled (:work-state (exists?)))
                        (throw (ex-info "open did not end the ACP turn before the jump" {:thread (exists?)})))
                      (props/reached! :closed-before-jump))
                    (props/reached! :opened)))))
      (poll!)
      (finally (server/stop! ctx)))
    ;; A third of the cases, since each restart waits for a new fake agy acp.
    (when (and (zero? (mod (count commands) 3)) (seq (:seen @m)) (empty? (:attached @m)))
      (let [ctx (start!)]
        (try (when (poll-writes-only-news! ctx (get-in ctx [:connectors :agy]))
               (throw (ex-info "a restart alone changed what the inbox shows" {:model @m})))
             (props/reached! :restarted)
             (when (some #(and (:final %) (str/ends-with? (str (:preview %)) " HOLD")) (shown ctx))
               (props/reached! :restarted-after-owner-spoke))
             (finally (server/stop! ctx)))))
    (let [calls (acp-calls fake)]
      (when-not (= (:acp @m) calls)
        (throw (ex-info "agy acp took other calls than the model" {:expected (:acp @m) :calls calls}))))
    true))

(def ^:private g-id (gen/elements ids))

(def ^:private poll-command-gens
  {:list (gen/tuple (gen/return :list) g-id (gen/elements [nil "Evolving Varv Inbox" "Fix ✓ tests"]) (gen/elements [nil "/srv/listed"]))
   :append (gen/tuple (gen/return :append) g-id g-record)
   :hook (gen/tuple (gen/return :hook) g-id (gen/elements ["/tmp" "/home/me/projects/utkik"]) (gen/elements [nil "tok-4" "tok-5"]))
   :spawn (gen/tuple (gen/return :spawn) g-id
                     (gen/tuple (gen/choose 100 104)
                                (gen/frequency [[4 (gen/return :conversation)] [1 (gen/return :r=)] [1 (gen/return :resume)]
                                                [2 (gen/return :print)] [1 (gen/return :fresh)] [1 (gen/return :other)]])
                                (gen/elements [nil "tok-4" "tok-5"])))
   :attach (gen/tuple (gen/return :attach) g-id (gen/tuple (gen/choose 100 104) (gen/elements ["tok-4" "tok-5"])))
   :exit (gen/tuple (gen/return :exit) g-id (gen/choose 100 104))
   :kaj (gen/tuple (gen/return :kaj) g-id gen/boolean)
   :poll (gen/return [:poll])
   :ask (gen/tuple (gen/return :ask) g-id)
   :send (gen/tuple (gen/return :send) g-id (gen/elements ["and the tests?" "go on ✓"]))
   :open (gen/tuple (gen/return :open) g-id)})

(def ^:private g-owner-speaks-last
  "An answered session in a Kaj pane that the owner writes to: a uniform walk
  ends this way in about one case in a thousand."
  (gen/let [id g-id
            text (gen/elements ["Plan the inbox" "second line first"])
            token (gen/elements ["tok-4" "tok-5"])
            pid (gen/choose 100 104)]
    [[:append id [:reply text :done]] [:list id nil "/srv/listed"] [:poll] [:attach id [pid token]] [:send id "go on ✓"]]))

(def ^:private g-turn-between-polls
  "A pasted request whose whole turn passes between two polls without a new
  reply: only the transcript's length tells its end from the last one's."
  (gen/let [id g-id
            token (gen/elements ["tok-4" "tok-5"])
            pid (gen/choose 100 104)]
    [[:open id] [:append id [:reply "text" :done]] [:list id nil "/srv/listed"] [:poll] [:kaj id false] [:attach id [pid token]] [:send id "go on ✓"] [:append id [:reply nil :done]] [:poll]]))

(def ^:private g-question-while-polling
  "A session polled idle whose next turn asks its owner something, and is
  polled while the question is open, then maybe once the turn ended."
  (gen/let [id g-id
            answered gen/boolean]
    (cond-> [[:open id] [:append id [:reply "text" :done]] [:list id nil "/srv/listed"] [:poll] [:ask id] [:poll]]
      answered (into [[:append id [:reply "text" :done]] [:poll]]))))

(def ^:private g-poll-case
  "Swarm: each case draws which commands it uses (always listing and
  polling, without which nothing is seen) and their weights. Some end with
  g-owner-speaks-last, g-turn-between-polls or g-question-while-polling."
  (gen/let [extra (gen/set (gen/elements [:append :hook :ask :send :open :spawn :attach :exit :kaj]))
            weights (gen/vector (gen/choose 1 10) (+ 2 (count extra)))
            commands (let [active (into [:list :poll] (sort extra))
                           g (gen/frequency (mapv (fn [w a] [w (poll-command-gens a)]) weights active))]
                       (gen/frequency [[2 (gen/vector g 0 10)] [1 (gen/vector g 0 40)]]))
            ending (gen/frequency [[6 (gen/return [])] [2 g-owner-speaks-last] [1 g-turn-between-polls] [1 g-question-while-polling]])]
    (into commands ending)))

(deftest poller-and-dispatch-agree-with-agy
  (props/check "agy poller model" 300 #{:beyond-limit :title-from-request :title-kept :hook-first :sent :opened
                                          :pasted :kaj-down-refused :unowned-live-process :loaded :steered
                                          :closed-before-jump :moved-without-news :restarted
                                          :restarted-after-owner-spoke :question-kept :silent-turn-ended}
               (prop/for-all [commands g-poll-case]
                 (poll-case commands))))

(deftest background-poller-starts-and-stops
  ;; kind 2: the real poller thread and agy acp process, woken by the status atom, not a clock.
  (let [fake (temp-dir "utkik-agy-fake")
        _ (write-listing! fake {id-a {:modified 1} id-b {:modified 2 :title "B"} id-old {:modified 0 :cwd "/srv"}})
        opts (merge (fake-acp-opts fake) {:brain-dir (temp-dir "utkik-agy-brain") :interval-ms 20})
        ctx (server/start! {:dir (temp-dir "utkik-agy-test") :connectors [:agy] :connector-opts {:agy opts}})
        {:keys [status ^Thread thread]} (get-in ctx [:connectors :agy])]
    (try
      (is (await! status 10000 #(<= 2 (:polls @status))))
      (is (= #{"af1f477c" "635035fb" "ba4bf264"}
             (set (for [s (:sections (:ok (u ctx :sections {:source :agy}))) t (:threads s)] (:handle t)))))
      (is (= {:kind :agy :conversation id-old :cwd "/srv"} (:jump (:ok (u ctx :thread {:id (str "agy:" id-old)}))))
          "session/list's cwd is in the jump from first sight")
      (finally (server/stop! ctx)))
    (testing "stopped, its thread is gone, so it polls no more"
      (is (not (.isAlive thread))))))

;; ---------------------------------------------------------------- hook

(deftest hook-payloads
  (is (= {:id (str "agy:" id-a) :handle "af1f477c" :work-state :working :project "utkik"
          :jump {:kind :agy :conversation id-a :cwd "/home/me/projects/utkik" :kaj-token "tok"}}
         (hook/thread-args {"conversationId" id-a "cwd" "/home/me/projects/utkik"} "pre" "tok")))
  (is (= :idle (:work-state (hook/thread-args {"conversationId" id-a} "stop" nil))))
  (is (nil? (hook/thread-args {"conversationId" "../../etc"} "pre" nil)) "an id that is not one is ignored")
  (is (= "pre" (hook/phase nil {"hookEventName" "PreInvocation"})))
  (is (= "post" (hook/phase nil {}))))

(def ^:private g-hook-op
  (gen/frequency
   [[9 (gen/let [conv (gen/choose 0 1)
                 phase (gen/frequency [[5 (gen/return "pre")] [1 (gen/return "start")] [2 (gen/return "tool")] [2 (gen/return "stop")]])
                 n (gen/frequency [[1 (gen/return 0)] [3 (gen/choose 1 3)]])
                 say (gen/elements [nil "" "Plan ✓" "<USER_REQUEST>\n\nFix it\nnow\n</USER_REQUEST>"])
                 model (gen/elements [nil "gemini-a" "gemini-b"])
                 sub (gen/frequency [[6 (gen/return nil)] [1 (gen/elements [:payload :env])]])]
         [:hook conv {:phase phase :n n :say say :model model :sub sub}])]
    [2 (gen/tuple (gen/return :settle) (gen/choose 0 1))]
    [1 (gen/tuple (gen/return :age) (gen/choose 0 1))]]))

(def ^:private g-stale-repeat
  "A turn whose first report has grown too old, and whose thread was marked
  idle, by its next model call: only then does a missing resend show, and the
  ops above end this way too rarely for the reach claim."
  (gen/let [conv (gen/choose 0 1)
            n (gen/choose 1 3)]
    (let [pre (fn [n] [:hook conv {:phase "pre" :n n}])]
      [(pre 0) [:age conv] [:settle conv] (pre n)])))

(def ^:private g-hook-ops
  (gen/let [ops (gen/vector g-hook-op 1 14)
            ending (gen/frequency [[3 (gen/return [])] [1 g-stale-repeat]])]
    (into ops ending)))

(defn- hook-model
  "Thread model M after hook event E of a root conversation, and whether utkik
  had to hear of it. :told is the work state the hook last reported in this
  turn, nil once that is too old to rely on."
  [m {:keys [phase n say model]}]
  (let [state ({"start" :working "pre" :working "tool" :waiting "stop" :idle} phase)
        title ({"Plan ✓" "Plan ✓" "<USER_REQUEST>\n\nFix it\nnow\n</USER_REQUEST>" "Fix it"} say)]
    (if (and (= "pre" phase) (pos? n) (= :working (:told m)))
      [m false]
      [(cond-> (assoc m :state state :told (when-not (= :idle state) state))
         (nil? (:title m)) (assoc :title title)
         model (assoc :model model))
       true])))

(deftest hooks-report-each-change-once
  (with-daemon [ctx {:connectors [:local]}]
    (let [seq-now #(:seq (req! ctx :ping {}))]
      (props/check "agy hook reports" 60 #{:repeat-unsent :subagent-ignored :waiting :titled :title-kept
                                           :settled-then-corrected :stale-report-resent}
        (prop/for-all [ops g-hook-ops]
          (let [env {"XDG_RUNTIME_DIR" (temp-dir "utkik-hook-run")}
                convs [(str (random-uuid)) (str (random-uuid))]]
            (loop [[[op c e] & more] ops ms [{} {}]]
              (if-not op
                true
                (let [id (convs c) tid (str "agy:" id) m (ms c)
                      check! (fn [m]
                               (let [t (:ok (u ctx :thread {:id tid}))
                                     shown {:state (:work-state t)
                                            :title (when-not (#{id (subs id 0 8)} (:title t)) (:title t))
                                            :model (get-in t [:meta :agy :model-name])}
                                     expected {:state (:state m) :title (:title m) :model (:model m)}]
                                 (when-not (= expected shown)
                                   (throw (ex-info (str "the thread is not what the hooks said: " (pr-str expected shown)) {:expected expected :shown shown})))
                                 (assoc ms c m)))]
                  (recur more
                         (case op
                           ;; what the reconciler does to a turn cancelled without its Stop hook
                           :settle (if (:state m)
                                     (do (req! ctx :upsert-thread! {:id tid :work-state :idle})
                                         (check! (assoc m :state :idle :settled true)))
                                     ms)
                           :age (let [f (fs/file (hook/sent-file env id))]
                                  (if (fs/exists? f)
                                    (do (.setLastModified f (- (System/currentTimeMillis) hook/resend-ms 1000))
                                        (assoc ms c (assoc m :aged (:told m) :told nil)))
                                    ms))
                           :hook
                           (let [{:keys [phase n say model sub]} e
                                 root (str (random-uuid))
                                 payload (cond-> {:conversationId id :cwd "/home/me/guix" :invocationNum n :lastUserInput say :modelName model}
                                           (= :payload sub) (assoc :rootConversationId root)
                                           (nil? sub) (assoc :rootConversationId id))
                                 env (cond-> env (= :env sub) (assoc "ANTIGRAVITY_ROOT_CONVERSATION_ID" root))
                                 before (seq-now)
                                 [m' heard] (if sub [m false] (hook-model m e))]
                             (hook/run [phase] (java.io.StringReader. (json/generate-string payload)) {:dir (:dir ctx) :env env :timeout-ms 5000})
                             (when-not (or heard (= before (seq-now)))
                               (throw (ex-info "a hook with no news wrote to the log" {:event e})))
                             (cond sub (props/reached! :subagent-ignored)
                                   (not heard) (props/reached! :repeat-unsent)
                                   :else (do (when (= :waiting (:state m')) (props/reached! :waiting))
                                             (when (and (:title m') (not (:title m))) (props/reached! :titled))
                                             (when (and (:title m) (#{"Plan ✓"} say) (not= say (:title m))) (props/reached! :title-kept))
                                             (when (and (:settled m) (= "pre" phase)) (props/reached! :settled-then-corrected))
                                             (when (and (= :working (:aged m)) (= "pre" phase) (pos? n)) (props/reached! :stale-report-resent))))
                             (check! (cond-> m' heard (dissoc :settled :aged)))))))))))))))

(def ^:private ages-ms {:now 0 :recent 90000 :old 3600000})

(def ^:private g-stuck
  "A working thread, and what agy's own list and session/list say of it."
  (gen/let [place (gen/frequency [[5 (gen/return :past-the-list)] [1 (gen/return :listed)] [1 (gen/return :unknown)]])
            status (gen/elements ["CASCADE_RUN_STATUS_IDLE" "CASCADE_RUN_STATUS_RUNNING" ""])
            busy (gen/frequency [[3 (gen/return 0)] [1 (gen/return 1)]])
            [news row] (gen/tuple (gen/elements [:now :recent :old :old]) (gen/elements [:now :recent :old :old :unreadable]))]
    {:place place :status status :busy busy :news news :row row}))

(deftest stale-working-threads-settle
  (let [fake (temp-dir "utkik-agy-fake")
        brain (temp-dir "utkik-agy-brain")
        db (:summaries-db (fake-acp-opts fake))
        iso-ago (fn [age] (str (.atOffset (java.time.Instant/ofEpochMilli (- (System/currentTimeMillis) (ages-ms age))) java.time.ZoneOffset/UTC)))]
    (sq/with-conn [c db]
      (sq/execute! c "create table conversation_summaries (conversation_id text primary key, status text not null default '', not_fully_idle integer not null default 0, last_modified_time datetime not null)"))
    (with-daemon [ctx {:connectors [:agy] :connector-opts {:agy (merge (fake-acp-opts fake) {:background false :brain-dir brain :proc-dir (temp-dir "utkik-agy-proc")})}}]
      (let [h (get-in ctx [:connectors :agy])]
        (props/check "stale working threads" 60 #{:said-idle :quiet :too-fresh :still-running :listed-kept :unknown-kept}
          (prop/for-all [cases (gen/vector g-stuck 1 6)]
            (let [cases (mapv #(assoc % :id (str (random-uuid))) cases)]
              (write-listing! fake (into {} (for [{:keys [id place]} cases :when (= :listed place)] [id {:modified 1}])))
              (doseq [{:keys [id place status busy news row]} cases]
                (when (= :listed place)
                  (fs/create-dirs (fs/parent (transcript brain id)))
                  (spit (str (transcript brain id)) (str (record-json [:user "still at it" :tagged] 0) "\n")))
                (when-not (= :unknown place)
                  (sq/with-conn [c db]
                    (sq/execute! c ["insert into conversation_summaries values (?, ?, ?, ?)" id status busy
                                    (if (= :unreadable row) "" (str/replace (iso-ago row) "T" " "))])))
                (req! ctx :upsert-thread! {:id (str "agy:" id) :work-state :working :updated-at (iso-ago news)}))
              (agy/poll-once! h)
              (doseq [{:keys [id place status busy news row] :as c} cases
                      :let [settles (and (= :past-the-list place) (= 0 busy)
                                         (case status
                                           "CASCADE_RUN_STATUS_IDLE" (not= :now news)
                                           "CASCADE_RUN_STATUS_RUNNING" false
                                           "" (= [:old :old] [news row])))
                            shown (:work-state (thread ctx (str "agy:" id)))]]
                (props/reached! (cond (= :listed place) :listed-kept
                                      (= :unknown place) :unknown-kept
                                      (and settles (= "" status)) :quiet
                                      settles :said-idle
                                      (= :now news) :too-fresh
                                      :else :still-running))
                (when-not (= (if settles :idle :working) shown)
                  (throw (ex-info "a working thread settled wrongly" {:case c :shown shown}))))
              true)))
        (testing "a database agy left unreadable costs only the reconciliation"
          (write-listing! fake {id-a {:modified 1}})
          (req! ctx :upsert-thread! {:id (str "agy:" id-b) :work-state :working})
          (doseq [suffix ["" "-wal" "-shm"]] (fs/delete-if-exists (str db suffix)))
          (spit db (apply str (repeat 200 "not a database ")))
          (is (= [id-a] (mapv :sessionId (agy/poll-once! h))))
          (is (:summaries-error @(:status h)))
          (is (= :working (:work-state (thread ctx (str "agy:" id-b))))))))))

(defn- run-hook
  "bin/utkik-agy-hook ARGS with STDIN against utkik DIR: {:exit :out :ms}."
  [dir stdin & args]
  (let [t0 (System/currentTimeMillis)
        r (apply p/shell {:in stdin :out :string :err :string :continue true
                          :extra-env {"UTKIK_DATA_DIR" dir "OSC7577_TOKEN" "pane-7" "KAJ_PANE" "7"}}
                 hook-bin args)]
    (assoc r :ms (- (System/currentTimeMillis) t0))))

(deftest hook-end-to-end
  (with-daemon [ctx {:connectors [:local]}]
    (let [payload (json/generate-string {:conversationId id-a :cwd "/home/me/projects/utkik"})]
      (testing "pre: stdout is {} and the session is working"
        (let [{:keys [exit out]} (run-hook (:dir ctx) payload "pre")]
          (is (= [0 "{}"] [exit (str/trim out)])))
        (let [t (thread ctx (str "agy:" id-a))]
          (is (= ["af1f477c" :working "utkik"] [(:handle t) (:work-state t) (:project t)]))
          ;; :agy-pid and :agy-start only when the test itself runs under agy
          (is (= {:kind :agy :conversation id-a :cwd "/home/me/projects/utkik" :kaj-token "pane-7" :kaj-pane "7"}
                 (dissoc (:jump t) :agy-pid :agy-start)))))
      (testing "stop: idle again"
        (is (= "{}" (str/trim (:out (run-hook (:dir ctx) payload "stop")))))
        (is (= :idle (:work-state (thread ctx id-a)))))
      (testing "garbage on stdin still answers {}"
        (let [{:keys [exit out]} (run-hook (:dir ctx) "not json" "pre")]
          (is (= [0 "{}"] [exit (str/trim out)]))))))
  (testing "utkik down: {} at once, exit 0"
    (let [{:keys [exit out ms]} (run-hook (temp-dir "utkik-agy-down") (json/generate-string {:conversationId id-a}) "pre")]
      (is (= [0 "{}"] [exit (str/trim out)]))
      (is (< ms 5000) "well inside a hook's patience, though snabb starts cold"))))
