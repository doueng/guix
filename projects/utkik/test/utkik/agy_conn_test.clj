(ns utkik.agy-conn-test
  "The agy connector on fixtures: `agy conversations list` output, a temp
  brain dir whose transcript.jsonl grows between polls, a recording runner in
  place of `agy -p`, and bin/utkik-agy-hook run as agy runs it. It never reads
  the live ~/.gemini or runs agy."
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
            [utkik.server :as server]))

(def root (-> (fs/path *file*) fs/absolutize fs/parent fs/parent fs/parent))

(def hook-bin (str (fs/path root "bin" "utkik-agy-hook")))

(def id-a "af1f477c-71e2-46a8-ba49-a77883d3afcc")
(def id-b "635035fb-2301-464d-bd5d-0d2e4980f9cc")
(def id-old "ba4bf264-b8ac-42ff-82ca-ae9d136a9679")

(def listing
  (str "Saved conversations: 3 (total 20.0 MB)\n\n"
       "ID                                    SIZE     MODIFIED          STATUS  TITLE\n"
       id-old "  9.3 MB   2026-12-03 13:40  idle    Guix Setup Refactoring\n"
       id-a "  3.1 MB   2026-12-19 12:29  active  Evolving Varv Inbox Architecture\n"
       id-b "  4.1 MB   2026-12-19 12:32  idle    (untitled)\n"
       "\nShowing 3 of 3 conversations (use --limit 0 to show all).\n"))

(defn- temp-dir [prefix] (str (fs/create-temp-dir {:prefix prefix})))

(defn- transcript [brain id] (agy/transcript-file brain id))

(defmacro ^:private with-daemon [[ctx opts] & body]
  `(let [~ctx (server/start! (merge {:dir (temp-dir "utkik-agy-test")} ~opts))]
     (try ~@body (finally (server/stop! ~ctx)))))

(defn- req! [ctx command args] (client/request! (:dir ctx) command args))

(defn- thread [ctx id] (req! ctx :thread {:id id}))

;; ---------------------------------------------------------------- pure

(deftest conversations-list
  (let [cs (agy/parse-conversations listing 30)]
    (is (= [id-b id-a id-old] (map :id cs)) "newest first, though agy prints oldest first")
    (is (= [nil "Evolving Varv Inbox Architecture"] (map :title (take 2 cs))) "(untitled) is no title")
    (is (= [:idle :active] (map :status (take 2 cs))))
    (is (string? (:updated-at (first cs))))
    (is (= [id-b] (map :id (agy/parse-conversations listing 1))) "the limit keeps the newest")
    (is (= [] (agy/parse-conversations "Saved conversations: 0\n" 30)))))

(deftest user-request-stripping
  (is (= "Do a deep dive on the tests"
         (agy/user-text "<USER_REQUEST>\n\nDo a deep dive on the tests\nsecond line\n</USER_REQUEST>\n<ADDITIONAL_METADATA>\nx\n</ADDITIONAL_METADATA>")))
  (is (= "plain prompt" (agy/user-text "<USER_SETTINGS_CHANGE>\nmodel\n</USER_SETTINGS_CHANGE>\nplain prompt")))
  (is (nil? (agy/user-text "<USER_REQUEST>\n  \n</USER_REQUEST>"))))

(deftest work-state-and-thread-args
  (is (= :idle (agy/work-state {:status :idle} {:mid-turn true})) "agy's idle wins")
  (is (= :working (agy/work-state {:status :active} {:mid-turn true})))
  (is (= :idle (agy/work-state {:status :active} {:mid-turn false})))
  (is (= {:id (str "agy:" id-b) :handle "635035fb" :title "Plan the inbox" :work-state :idle
          :updated-at "t" :preview "Done." :final "Done.\nMore." :final-from "agy"}
         (agy/thread-args {:id id-b :status :idle} {:first-input "Plan the inbox" :final "Done.\nMore." :updated-at "t"}))))

(defn- await!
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

;; ---------------------------------------------------------------- poller model

(def ^:private ids [id-a id-b id-old])

(defn- u
  "COMMAND in the daemon CTX, in process: {:ok v} or {:error kw}."
  [ctx command args]
  (server/handle ctx {:token (:token ctx) :command command :args args}))

(defn- listing-text
  "`agy conversations list` output for model sessions LISTED, oldest first."
  [listed]
  (str "Saved conversations: " (count listed) " (total 1.0 MB)\n\n"
       "ID                                    SIZE     MODIFIED          STATUS  TITLE\n"
       (apply str (for [[id {:keys [title status modified]}] (sort-by (comp :modified val) listed)]
                    (format "%s  1.0 MB   %s  %-6s  %s\n" id
                            (.format (.plusMinutes (java.time.LocalDateTime/parse "2026-12-19T12:00") modified)
                                     (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm"))
                            (name status) (or title "(untitled)"))))))

(defn- top
  "The model sessions a poll with LIMIT sees: the newest."
  [m limit]
  (set (take limit (map key (sort-by (comp - :modified val) (:listed m))))))

(def ^:private limit 2)

(defn- model-jump
  "The jump the model's hooks gave session ID: its cwd and Kaj pane token."
  [m id]
  (cond-> {:kind :agy :conversation id}
    (get-in m [:cwd id]) (assoc :cwd (get-in m [:cwd id]))
    (get-in m [:token id]) (assoc :kaj-token (get-in m [:token id]))))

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

(defn- check-polled!
  "Each session this poll saw (TOP) is a thread with the model's title, work
  state, final and jump; one seen before but now past the limit keeps its
  thread and jump, frozen; a session never seen nor hooked is no thread."
  [ctx m top]
  (doseq [id ids
          :let [tid (str "agy:" id)
                t (:ok (u ctx :thread {:id tid}))
                {:keys [title status]} (get-in m [:listed id])
                s (model-summary (get-in m [:records id]))
                expected (when ((:seen m) id)
                           (cond-> {:handle (subs id 0 8)
                                    :jump (model-jump m id)}
                             (top id) (assoc :title (or title (:first-input s) (subs id 0 8))
                                             :work-state (if (or (= :idle status) (not (:mid-turn s))) :idle :working)
                                             :final (:final s))))]]
    (cond expected
          (let [actual (select-keys t (keys expected))]
            (when-not (= (normal expected) (normal actual))
              (throw (ex-info (str tid " disagrees with the model") {:expected expected :actual actual :model m}))))
          (get-in m [:cwd id]) nil
          t (throw (ex-info (str tid " exists though no poll saw it") {:thread t :model m})))))

(defn- poll-case
  "Runs generated agy-side events and owner actions against a fresh daemon
  whose agy poller reads a fixture listing and brain dir and whose runner
  records `agy -p` and appends the request to the transcript as agy does.
  Live agy processes are files in a fixture proc dir, and the Kaj paster
  records pastes, refusing them while Kaj is down."
  [commands]
  (let [brain (temp-dir "utkik-agy-brain")
        proc (temp-dir "utkik-agy-proc")
        m (atom {:listed {} :records {} :cwd {} :token {} :procs {} :kaj-down false :seen #{} :n 0})
        runs (atom [])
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
        opts {:brain-dir brain :limit limit :list-fn #(listing-text (:listed @m)) :proc-dir proc
              :paster (fn [pane text] (when-not (:kaj-down @m) (swap! pastes conj [pane text])))
              :runner (fn [argv o]
                        (swap! runs conj [argv o])
                        (append-record! (nth argv 2) [:user (nth argv 4) :tagged]))}
        ctx (server/start! {:dir (temp-dir "utkik-agy-test") :connectors [:agy] :connectors? false
                            :connector-opts {:agy opts}})
        state (atom {:tails {} :sent {}})
        poll! (fn []
                (agy/poll-once! (:conn-ctx ctx) opts state)
                (let [seen (top @m limit)]
                  (when (some #(not ((top @m limit) %)) (keys (:listed @m))) (props/reached! :beyond-limit))
                  (swap! m update :seen into seen)
                  (check-polled! ctx @m seen)
                  (let [before (:seq (:ok (u ctx :ping {})))]
                    (agy/poll-once! (:conn-ctx ctx) opts state)
                    (when-not (= before (:seq (:ok (u ctx :ping {}))))
                      (throw (ex-info "a poll with nothing new wrote" {:model @m}))))))]
    (try
      (doseq [[op id x y] commands
              :let [tid (str "agy:" id)
                    exists? #(:ok (u ctx :thread {:id tid}))]]
        (case op
          :list (do (swap! m #(-> % (update :n inc) (assoc-in [:listed id] {:title x :status y :modified (inc (:n %))})))
                    (when (and (nil? x) (seq (get-in @m [:records id]))) (props/reached! :title-from-request)))
          :append (append-record! id x)
          :hook (do (u ctx :upsert-thread! {:id tid :jump (cond-> {:kind :agy :conversation id :cwd x} y (assoc :kaj-token y))})
                    (swap! m #(-> % (assoc-in [:cwd id] x) (assoc-in [:token id] y)))
                    (when-not ((:seen @m) id) (props/reached! :hook-first)))
          :poll (poll!)
          :spawn (spawn! id x)
          ;; agy resumed in a Kaj pane, and its hook told utkik the pane's token
          :attach (let [[pid token] x]
                    (spawn! id [pid :conversation token])
                    (u ctx :upsert-thread! {:id tid :jump {:kind :agy :conversation id :cwd "/tmp" :kaj-token token}})
                    (swap! m #(-> % (assoc-in [:cwd id] "/tmp") (assoc-in [:token id] token))))
          :exit (do (fs/delete-tree (fs/path proc (str x)))
                    (swap! m update :procs dissoc x))
          :kaj (swap! m assoc :kaj-down x)
          :send (when (exists?)
                  (let [runs-before (count @runs)
                        pastes-before (count @pastes)
                        owner (model-owner @m id)
                        pasted? (and owner (not (:kaj-down @m)))]
                    (u ctx :note! {:thread tid :text x})
                    (if pasted?
                      (do (when-not (and (= [owner x] (peek @pastes)) (= runs-before (count @runs)))
                            (throw (ex-info "a send to a live conversation did not paste into its pane alone"
                                            {:owner owner :pastes @pastes :runs @runs :model @m})))
                          ;; the live agy takes the paste as its next request
                          (append-record! id [:user x :tagged])
                          (props/reached! :pasted))
                      (let [expected [["agy" "--conversation" id "-p" x] {:dir (get-in @m [:cwd id])}]]
                        (when-not (and (= expected (peek @runs)) (= (inc runs-before) (count @runs))
                                       (= pastes-before (count @pastes)))
                          (throw (ex-info "send did not run agy -p alone" {:expected expected :runs @runs :pastes @pastes :model @m})))
                        (cond owner (props/reached! :kaj-down-fallback)
                              (some (fn [[_ pid]] (= id pid)) (vals (:procs @m))) (props/reached! :unowned-live-process)))))
                  (when-not (= :working (:work-state (exists?)))
                    (throw (ex-info "a sent session is not working" {:thread (exists?)})))
                  (props/reached! :sent))
          :open (when (exists?)
                  (let [expected (model-jump @m id)
                        j (:jump (:ok (u ctx :open! {:thread tid})))]
                    (when-not (= expected j) (throw (ex-info "open answered the wrong jump" {:expected expected :jump j})))
                    (props/reached! :opened)))))
      (poll!)
      true
      (finally (server/stop! ctx)))))

(def ^:private g-id (gen/elements ids))

(def ^:private poll-command-gens
  {:list (gen/tuple (gen/return :list) g-id (gen/elements [nil "Evolving Varv Inbox" "Fix ✓ tests"]) (gen/elements [:idle :active]))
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
   :send (gen/tuple (gen/return :send) g-id (gen/elements ["and the tests?" "go on ✓"]))
   :open (gen/tuple (gen/return :open) g-id)})

(def ^:private g-poll-case
  "Swarm: each case draws which commands it uses (always listing and
  polling, without which nothing is seen) and their weights."
  (gen/let [extra (gen/set (gen/elements [:append :hook :send :open :spawn :attach :exit :kaj]))
            weights (gen/vector (gen/choose 1 10) (+ 2 (count extra)))
            commands (let [active (into [:list :poll] (sort extra))
                           g (gen/frequency (mapv (fn [w a] [w (poll-command-gens a)]) weights active))]
                       (gen/frequency [[2 (gen/vector g 0 10)] [1 (gen/vector g 0 40)]]))]
    commands))

(deftest poller-and-dispatch-agree-with-agy
  (props/check "agy poller model" 100 #{:beyond-limit :title-from-request :hook-first :sent :opened
                                          :pasted :kaj-down-fallback :unowned-live-process}
               (prop/for-all [commands g-poll-case]
                 (poll-case commands))))

(deftest background-poller-starts-and-stops
  ;; kind 2: the real poller thread, woken by its own status atom, not a clock.
  (let [calls (atom 0)
        ;; The first listing fails, as agy does when it is not installed yet.
        list-fn (fn [] (if (= 1 (swap! calls inc)) (throw (ex-info "agy: not found" {})) listing))
        opts {:brain-dir (temp-dir "utkik-agy-brain") :list-fn list-fn :interval-ms 20}
        ctx (server/start! {:dir (temp-dir "utkik-agy-test") :connectors [:agy] :connector-opts {:agy opts}})
        {:keys [status ^Thread thread]} (get-in ctx [:connectors :agy])]
    (try
      (is (await! status 10000 #(<= 2 (:polls @status))) "a listing that failed is reported, and the poller kept going")
      (is (< 2 @calls))
      (is (= #{"af1f477c" "635035fb" "ba4bf264"}
             (set (for [s (:sections (:ok (u ctx :sections {:source :agy}))) t (:threads s)] (:handle t)))))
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

(defn- run-hook
  "bin/utkik-agy-hook ARGS with STDIN against utkik DIR: {:exit :out :ms}."
  [dir stdin & args]
  (let [t0 (System/currentTimeMillis)
        r (apply p/shell {:in stdin :out :string :err :string :continue true
                          :extra-env {"UTKIK_DATA_DIR" dir "OSC7577_TOKEN" "pane-7"}}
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
          (is (= {:kind :agy :conversation id-a :cwd "/home/me/projects/utkik" :kaj-token "pane-7"} (:jump t)))))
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
