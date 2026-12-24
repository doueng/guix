(ns varv.super.pane
  "`varv inbox`: the verbs behind the Inbox in Tern's varv module, which shows
  `split` and calls the rest from its keys.
  The controller reloads it through the port `register` records. Picks and
  notes are the thread's draft in the controller, which the phone shows too,
  until `send` turns it into one reply, and so is what you have read. The
  selection is this client's and lives in ~/.local/state/varv/inbox.edn. Bare
  `varv inbox` replaces itself with Tern on the Inbox; `varv inbox goto T`
  shows thread T there as a notification's click does (Kaj's Cmd+Y, T635)."
  (:require [babashka.classpath :as classpath]
            [varv.sysenv :as sysenv]
            [babashka.fs :as fs]
            [varv.super.client :as client]
            [varv.super.model :as model]
            [varv.super.notify :as notify]
            [varv.version :as version]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def ^:dynamic *state-file* nil)

(defn- state-file []
  (or *state-file* (str (fs/path (sysenv/app-dir (or (sysenv/getenv "XDG_STATE_HOME") (fs/expand-home "~/.local/state"))) "inbox.edn"))))

(defn client-state []
  (let [f (state-file)]
    (if (fs/exists? f) (edn/read-string (slurp f)) {})))

(defn- save-client-state! [s]
  (fs/create-dirs (fs/parent (state-file)))
  (let [tmp (fs/create-temp-file {:dir (fs/parent (state-file)) :prefix ".inbox"})]
    (spit (str tmp) (pr-str s))
    (fs/set-posix-file-permissions tmp "rw-------")
    (fs/move tmp (state-file) {:atomic-move true :replace-existing true})))

(defn with-state-lock! [f]
  (fs/create-dirs (fs/parent (state-file)))
  (with-open [ch (java.nio.channels.FileChannel/open (fs/path (str (state-file) ".lock"))
                  (into-array java.nio.file.OpenOption [java.nio.file.StandardOpenOption/CREATE java.nio.file.StandardOpenOption/WRITE]))]
    (loop [attempts 0]
      (if (try (.tryLock ch) (catch Exception _ nil))
        (f)
        (if (< attempts 500)
          (do (Thread/sleep 10) (recur (inc attempts)))
          (throw (ex-info "Inbox state lock unavailable" {:error :busy})))))))

(defn select!
  "Record that the Inbox cursor is on thread ID, and on ASK when given, for voice."
  [id & [ask]]
  (with-state-lock! #(save-client-state! (assoc (client-state) :selected (cond-> {:thread id :at (System/currentTimeMillis)} ask (assoc :ask ask))))))

(defn- call! [request]
  (let [{:keys [ok error message data]} (client/call! request)]
    (if error
      (throw (ex-info (str (name error) (when message (str ": " message))) (assoc data :error error)))
      ok)))

(defn- age [iso]
  (when iso
    (let [s (quot (- (System/currentTimeMillis) (.toEpochMilli (java.time.Instant/parse iso))) 1000)]
      (cond (< s 60) "now" (< s 3600) (str (quot s 60) "m") (< s 86400) (str (quot s 3600) "h") :else (str (quot s 86400) "d")))))

(defn- first-line [s] (first (str/split-lines (str s))))

(defn- indent [prefix s]
  (str/join "\n" (map #(str prefix %) (str/split-lines (str s)))))

(defn- org-ask
  "The org subtree of open ASK, with DRAFT's pick and answer for it."
  [{:keys [id text options recommended kind revision evidence-sha details evidence]} draft]
  (let [picked (get-in draft [:picks id])
        answer (get-in draft [:answers id])]
    (str/join "\n"
              (concat [(str "** " id " " text (when (not= :question kind) (str "  [" (name kind) "]")))]
                      (when (= :review kind)
                        [(str "   revision " revision "  evidence " (subs (str evidence-sha "        ") 0 8) "  A approve")])
                      (map-indexed (fn [i {oid :id label :label}]
                                     (str "   " (inc i) ". " label
                                          (when (= oid recommended) "  (recommended)")
                                          (when (= oid picked) "  <- picked")))
                                   options)
                      (when (or details evidence)
                        (concat ["*** Details"]
                                (when details [(indent "    " details)])
                                (when evidence [(str "    " (if (str/starts-with? evidence "/") (str "[[file:" evidence "][" evidence "]]") evidence))])))
                      ["*** Answer"]
                      [(if (str/blank? answer) "" (indent "    " answer))]))))

(defn- org-followup
  "The org subtree of follow-up F that waits on the person: its title, then
  why, and its brief and evidence folded under Details."
  [{:keys [id title severity why brief evidence due by imported]}]
  (str/join "\n"
            (concat [(str "** " id " " title "  [follow-up · " (name severity) (when due " · due again") (when imported " · imported") "]")
                     (str "   Why: " (first-line why) "  (from " by ")  a accept  d defer  x dismiss")
                     "*** Details"
                     (indent "    " brief)]
                    (when evidence [(str "    " (if (str/starts-with? evidence "/") (str "[[file:" evidence "][" evidence "]]") evidence))]))))

(defn- org-final
  "The org subtree of the last message W wrote, TEXT whole or else its
  PREVIEW. Indented, so no line of it reads as a heading."
  [w text preview]
  (str "** Last message from " w "\n" (indent "   " (or text preview))))

(defn org-thread
  "The org subtree of one thread T in SECTION: its heading, open asks and
  follow-ups (else its line), draft note, and last message (or placeholder
  when :final is :loading)."
  [section {:keys [id title line came-back updated-at execution asks followups draft model final final-from final-preview]}]
  (str/join "\n"
            (concat [(str "* " (str/upper-case (name section)) " " id " " title
                          (if came-back " (came back)" "")
                          (if model (str " [" model "]") "")
                          (let [tail (str/join " · " (remove str/blank? [(when-not (contains? #{nil :none} execution) (name execution)) (age updated-at)]))]
                            (when-not (str/blank? tail) (str "  " tail))))]
                    (if (or (seq asks) (seq followups))
                      (concat (map #(org-ask % draft) asks) (map org-followup followups))
                      (when-let [l (some-> line first-line not-empty)] [(str "  " l)]))
                    (when-let [n (not-empty (:note draft))] [(str "  note: " n)])
                    (cond (and final-from (= :loading final)) [(org-final final-from "…" nil)]
                          (and final-from (or final final-preview)) [(org-final final-from final final-preview)]))))

(defn org-view
  "The Inbox outline of SECTIONS, in section order: each thread's heading
  starts with its section and id, then its open asks, else its line, then the
  last message its latest Worker wrote once that Worker's turn is over."
  [{:keys [sections]}]
  (str/join "\n"
            (for [{:keys [section threads]} sections
                  t threads]
              (org-thread section t))))

(defn header
  "The Inbox's first line: what needs you, a paused Router, the processes on older code, then the keys."
  [{:keys [badge router]} stale]
  (format "varv inbox · %d need you%s%s   1-9 pick  . recommended  i answer/note  s/C-n send  S send all  TAB fold  RET open  A approve  r/m read  M all read  U unread  D dismiss  a archive  x cancel  on a follow-up: a accept  d defer  x dismiss  R router  J jjui (q closes)  gJ close jjui  gr reload  g? help" badge
          (if-let [l (:line router)] (str " · " l) "")
          (if (seq stale) (str " · old code: " (str/join ", " stale)) "")))

(defn- sections
  "The controller's sections in the current order."
  []
  (call! {:command :sections :args {:final :full}}))

(defn- thread [id] (call! {:command :thread :args {:id id}}))

(defn- one-line [s] (str/trim (str/replace (str s) #"\s+" " ")))

(defn split-rows
  "The #+thread lines of SECTIONS, one per thread in section order, with
  unseen=1 marking an unread change. Each field is key=value, tab-separated,
  so a reader finds them by name."
  [{:keys [sections]}]
  (for [{:keys [section threads]} sections
        {:keys [id title status asks updated-at worker] :as t} threads]
    (str "#+thread: " (str/join "\t" (for [[k v] [[:id id] [:section (name section)] [:status (some-> status name)] [:asks (count asks)]
                                                   [:age (or (age updated-at) "")] [:unseen (if (model/unread? t) 1 0)]
                                                   [:worker (or worker "")] [:title (one-line title)]]]
                                         (str (name k) "=" v))))))

(def ^:private progress-kinds
  {:milestone "milestone" :note "note" :ask-opened "asked" :reply-sent "replied" :worker-started "started"
   :worker-finished "finished" :worker-steered "steered" :asks-answered-in-chat "in chat"})

(defn- progress-text [{:keys [kind data]}]
  (case kind
    (:milestone :note) (:text data)
    :ask-opened (str (:id data) " " (:text data))
    :reply-sent (str (:id data) " " (str/join " " (concat (keys (:picks data)) (keys (:answers data))))
                     (when-not (str/blank? (:note data)) (str " note: " (:note data))))
    :worker-started (:id data)
    :worker-finished (str (:id data) " " (some-> (:state data) name)
                          (when-let [l (:landed data)] (str ", landed " (subs l 0 (min 8 (count l))))))
    :worker-steered "by the Router"
    :asks-answered-in-chat (str/join " " (:asks data))))

(def ^:private progress-time (java.time.format.DateTimeFormatter/ofPattern "MM-dd HH:mm"))

(defn split-progress
  "The #+progress lines of thread ID from its EVENTS: the newest N that tell
  how its work went, oldest first, each with its local time."
  [id events n]
  (for [{:keys [at kind] :as e} (take-last n (filter (comp progress-kinds :kind) events))]
    (str "#+progress: " (str/join "\t" [id
                                        (try (.format progress-time (.atZone (java.time.Instant/parse at) (java.time.ZoneId/systemDefault)))
                                             (catch Exception _ ""))
                                        (progress-kinds kind)
                                        (one-line (progress-text e))]))))

(defn- open-ask
  "Thread T's open ask ASK, else with no ASK its newest open ask."
  [{:keys [asks]} ask]
  (let [open (sort-by :seq (filter #(= :open (:state %)) asks))]
    (if ask (some #(when (= ask (:id %)) %) open) (last open))))

(defn pick!
  "Save option N (1-based) of open ask ASK on thread ID, else of its newest
  open ask. A named ask that is no longer open is refused, so a caller that
  judged one ask never picks on another."
  [id n & {expected :ask}]
  (let [ask (open-ask (thread id) expected)
        option (nth (:options ask) (dec n) nil)]
    (when (and expected (nil? ask))
      (throw (ex-info (str "The ask on " id " changed; look again") {:error :stale})))
    (when (and ask option)
      (call! {:command :draft! :args {:thread id :pick [(:id ask) (:id option)]}}))))

(defn answer!
  "Save TEXT as the free-text answer to ask ASK in thread ID's draft; blank
  TEXT removes it."
  [id ask text]
  (call! {:command :draft! :args {:thread id :answer [ask text]}}))

(defn send!
  "Send thread ID's draft as one reply, which removes the draft. ANSWERS,
  {ask text}, are what the Inbox shows typed under each ask; they replace the
  draft's, and a blank one drops it. Nothing to send sends nothing. A stale
  draft is reported, not resent."
  [id & {:keys [answers]}]
  (let [t (thread id)
        {:keys [picks note asks-version] :or {asks-version (:asks-version t)}} (:draft t)
        answers (into {} (remove (comp str/blank? val))
                      (merge (get-in t [:draft :answers]) (update-vals (or answers {}) str/trim)))]
    (when (or (seq picks) (seq answers) (not (str/blank? note)))
      (call! {:command :reply! :args (cond-> {:thread id :asks-version asks-version :picks (or picks {}) :note note}
                                       (seq answers) (assoc :answers answers))}))))

(defn approve!
  "Approve open review ask ASK on thread ID, else its newest, at the revision
  and evidence it shows. The controller refuses it as stale if either moved."
  [id & [ask]]
  (let [{:keys [asks]} (thread id)]
    (when-let [a (last (sort-by :seq (filter #(and (= :open (:state %)) (= :review (:kind %)) (or (nil? ask) (= ask (:id %)))) asks)))]
      (call! {:command :approve! :args {:thread id :ask (:id a) :revision (:revision a) :evidence-sha (:evidence-sha a)}}))))

(defn accept!
  "Accept follow-ups IDS: one Worker takes them, on a new thread linked to
  theirs. Returns {:thread :id :state}."
  [ids]
  (call! {:command :accept-followups! :args {:ids (vec ids)}}))

(defn defer!
  "Defer follow-ups IDS until WHEN: a date (2026-12-20), tomorrow, next week,
  or a thread (T12) whose Worker must finish first."
  [ids when]
  (let [w (str/trim (str when))
        today (java.time.LocalDate/now)
        args (cond (re-matches #"(?i)t\d+" w) {:after (str/upper-case w)}
                   (= "tomorrow" w) {:until (str (.plusDays today 1))}
                   (= "next week" w) {:until (str (.plusDays today 7))}
                   :else {:until w})]
    (call! {:command :triage-followups! :args (merge {:ids (vec ids) :to :deferred} args)})))

(defn dismiss!
  "Dismiss follow-ups IDS, optionally saying REASON."
  ([ids] (dismiss! ids nil))
  ([ids reason]
   (call! {:command :triage-followups!
           :args (cond-> {:ids (vec ids) :to :dismissed}
                   (not (str/blank? reason)) (assoc :reason reason))})))

(defn note!
  "Save LINE as the note of thread ID's draft."
  [id line]
  (call! {:command :draft! :args {:thread id :note line}}))

(defn cancel!
  "Cancel thread ID's Worker, archived or not: the way to stop one whose
  session is gone, which nothing else ends."
  [id]
  (call! {:command :cancel! :args {:thread id :reason "Cancelled from the inbox"}}))

(defn read!
  "Mark threads IDS read, or unread when READ is false; [\"all\"] is every
  thread now unread."
  [ids read]
  (let [ids (if (= ["all"] ids)
              (for [{:keys [threads]} (:sections (sections)) t threads :when (model/unread? t)] (:id t))
              ids)]
    (call! {:command :read! :args {:threads (vec ids) :read read}})))

(defn- buffer
  "The session name of thread ID's latest Worker, running or finished, or an
  error naming why there is none."
  [id]
  (let [w (last (:workers (thread id)))]
    (or (:buffer w)
        (throw (ex-info (str id (if w (str "'s Worker " (:id w) " has no buffer") " has no Worker")) {:error :no-buffer})))))

(defn workdir
  "Where thread T's latest Worker works: its jj workspace while that still
  exists, else the repo it was started on, or an error naming why there is none."
  [{:keys [id workers]}]
  (let [w (last workers)]
    (or (some #(when (and % (fs/directory? %)) (str %)) [(:workspace w) (:repo w)])
        (throw (ex-info (str id (if w (str "'s Worker " (:id w) " has no workspace or repo") " has no Worker")) {:error :no-dir})))))

(def ^:private lib-dir
  "guix's desktop/lib, where resume.clj lives, loaded only by tern-attach!, so
  that varv run with -cp src, as its tests do, needs nothing outside it:
  VARV_DESKTOP_LIB, else the guix checkout this varv sits in, else
  ~/guix/desktop/lib (varv in its own repo, T359)."
  (or (sysenv/getenv "VARV_DESKTOP_LIB")
      (some-> *file* fs/real-path (fs/path "../../../../../../lib") fs/normalize (#(when (fs/exists? (fs/path % "resume.clj")) (str %))))
      (str (fs/path (fs/home) "guix" "desktop" "lib"))))

(defn- tern-attach!
  "Replace this process with Tern on the Inbox (T258), reported to Rex as
  `varv inbox` so a restart brings it back. Tern runs under the name varv, the
  report's program, which Rex matches the pane against; under tern Rex
  refuses the report."
  []
  (some-> lib-dir classpath/add-classpath)
  ((requiring-resolve 'resume/exec!) {:argv ["tern"] :env (assoc (into {} (System/getenv)) "TERN_VARV" "inbox")
                                      :report {:argv ["varv" "inbox"]} :arg0 "varv"}))

(defn -main
  "varv inbox opens the Inbox in Tern; the verbs are what its keys call."
  [& [verb id n & more]]
  (try
    (case verb
      nil (tern-attach!)
      "org" (let [s (sections)] (println (header s (version/stale (client/data-dir)))) (println (org-view s)))
      "split" (let [s (sections)]
                (println (header s (version/stale (client/data-dir))))
                (doseq [l (split-rows s)] (println l))
                (when id
                  (println (str "#+selected: " id))
                  (doseq [l (split-progress id (call! {:command :events :args {:thread id}}) 8)] (println l)))
                (when (= "select" n) (select! id))
                (println (org-view s)))
      "select" (select! id n)
      "goto" (if (and id (re-matches #"T\d+" id))
               (notify/click! {:thread id :ask n})
               (throw (ex-info "goto needs a thread id such as T12" {:error :invalid})))
      "clear" (call! {:command :discard-draft! :args {:thread id}})
      "pick" (pick! id (parse-long n) :ask (first more))
      "answer" (answer! id n (str/join " " more))
      "send" (send! id :answers (some-> n edn/read-string))
      "note" (let [line (str/trim (str/join " " (remove nil? (cons n more))))]
               (when (str/blank? line) (throw (ex-info "A note needs text" {:error :invalid})))
               (note! id line))
      "approve" (approve! id n)
      "dismiss" (call! {:command :dismiss! :args {:thread id}})
      "resume" (if (= "router" id)
                 (call! {:command :pause-ended! :args {:subject "router" :how :now}})
                 (call! {:command :resume! :args {:thread id}}))
      "unpause" (call! {:command :pause-ended! :args {:subject id :how :cancel}})
      "archive" (call! {:command :archive! :args {:thread id}})
      "cancel" (println (cancel! id))
      "read" (read! (remove nil? (list* id n more)) true)
      "unread" (read! (remove nil? (list* id n more)) false)
      "buffer" (println (buffer id))
      "dir" (println (workdir (thread id)))
      "register" (client/register-view! (client/super-dir) (parse-long id))
      "dnd" (let [f (client/policy-file)]
              (println (if (notify/toggle-dnd! (when (fs/exists? f) (edn/read-string (slurp (str f)))))
                         "Do not disturb: varv notifications are off; gn turns them on"
                         "varv notifications are on")))
      (println "usage: varv inbox [org|split [T [select]]|select T [ASK]|goto T [ASK]|pick T N [ASK]|answer T ASK TEXT|send T [ANSWERS]|clear T|approve T [ASK]|note T TEXT|dismiss T|resume T|resume router|unpause T|unpause router|archive T|cancel T|read T...|all|unread T...|buffer T|dir T|register PORT|dnd]"))
    (catch clojure.lang.ExceptionInfo e
      (binding [*out* *err*] (println "varv inbox:" (ex-message e)))
      (System/exit 1))))
