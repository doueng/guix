(ns varv.harness-property-test
  "Random inputs for the four stores outside super that keep a session's state
  across a crash: the wf journal, the mailbox, the REPL checkpoint and the
  transcript. Each property drives the real functions on temp directories and
  checks the rule the store promises."
  (:require [babashka.fs :as fs]
            [varv.checkpoint :as checkpoint]
            [varv.hermetic :as hermetic]
            [varv.inbox :as inbox]
            [varv.repl :as repl]
            [varv.session :as session]
            [varv.super.model :as model]
            [varv.transcript :as transcript]
            [varv.workflow :as wf]
            [clojure.string :as str]
            [varv.props :as props]
            [clojure.test :as t :refer [deftest use-fixtures]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(use-fixtures :once hermetic/fixture)

(defn- temp-dir [] (str (fs/create-temp-dir {:prefix "harness-property"})))

(defn- with-temp-dir [f]
  (let [d (temp-dir)]
    (try (f d)
         (finally (fs/delete-tree d)))))

(defn- passes [trials property & opts]
  (apply props/check (str (first t/*testing-vars*)) trials property opts))

(def ^:private journal-step
  (gen/one-of [(gen/tuple (gen/return :attest) (gen/elements [{:pass? true} {:pass? false} {:pending? true}]) gen/string)
               (gen/tuple (gen/return :set) gen/string)
               (gen/tuple (gen/return :verdict) (gen/elements [:pass :fail]) gen/string)
               (gen/tuple (gen/return :abandon) gen/string)]))

(defn- journal-events
  "The events STEP adds to a run in state ST, as attest!, set-commands!,
  verdict! and abandon! choose them, or none when the run's status refuses it."
  [st [kind a b]]
  (let [at {:phase (:phase st) :visit (get-in st [:visits (:phase st)])}
        active? (= :active (:status st))]
    (case kind
      :attest (when active?
                (let [attested (merge {:type :attest :claim b :outcome (wf/outcome [a]) :gates [a]} at)]
                  (into [attested] (wf/decide (wf/run-workflow st) (wf/fold-event st attested) [a]))))
      :set (when active? [{:type :set :check a}])
      :verdict (when active? [(merge {:type :verdict :verdict a :by "reviewer" :note b} at)])
      :abandon (when (#{:active :blocked} (:status st)) [{:type :abandon :reason a}]))))

(defn- run-steps!
  "Start a run of workflow W in CWD, apply STEPS to it and return [id states],
  where states holds, after each event written, the fold of the events written
  so far. CHECK is called with the id and that fold after every event."
  [w cwd steps check]
  (let [id (wf/start! w {:cwd cwd :task "t\n\"quoted\"" :check "true" :bench "true"})
        append! (fn [states event]
                  (let [st (wf/fold-event (peek states) (#'wf/append! id event))]
                    (check id st)
                    (conj states st)))
        started (#'wf/current id)]
    [id (reduce (fn [states step] (reduce append! states (journal-events (peek states) step)))
                [{} started]
                steps)]))

(defn- with-wf-state [f]
  (with-temp-dir
    (fn [root]
      (let [cwd (str (fs/create-dirs (fs/path root "cwd")))]
        (with-redefs [wf/state-root (fn [] root)
                      wf/session-run-file (constantly nil)]
          (f cwd))))))

(def ^:private workflows [:bug-fix :change :investigation :quick :skill-review])

(deftest property-a-wf-run-read-back-is-the-fold-of-what-was-written
  (passes 80
          (prop/for-all [w (gen/elements workflows)
                         steps (gen/vector journal-step 0 25)]
            (with-wf-state
              (fn [cwd]
                (let [same (atom true)
                      [_ states] (run-steps! w cwd steps (fn [id st] (when (not= st (#'wf/current id)) (reset! same false))))
                      final (peek states)]
                  (props/reached! w)
                  (props/reached! :abandoned (= :abandoned (:status final)))
                  (props/reached! :finished-or-blocked (#{:done :blocked} (:status final)))
                  @same))))
          :reach #{:bug-fix :change :investigation :quick :skill-review :abandoned :finished-or-blocked}))

(defn- cut-line
  "LINES as a journal's text with line I cut after a share N/1000 of its
  characters, at least one and never all, and the lines after it whole."
  [lines i n]
  (let [line (nth lines i)
        k (inc (mod n (dec (count line))))]
    (apply str (map-indexed (fn [j l] (cond (< j i) (str l "\n")
                                            (= j i) (str (subs l 0 k) (when (< i (dec (count lines))) "\n"))
                                            :else (str l "\n")))
                            lines))))

(deftest property-a-torn-last-journal-line-is-dropped
  (passes 60
          (prop/for-all [w (gen/elements workflows)
                         steps (gen/frequency [[1 (gen/return [])] [3 (gen/vector journal-step 1 15)]])
                         n gen/nat]
            (with-wf-state
              (fn [cwd]
                (let [[id states] (run-steps! w cwd steps (fn [_ _]))
                      file (str (#'wf/journal-file id))
                      lines (str/split-lines (slurp file))
                      last-i (dec (count lines))
                      before (apply str (map (fn [l] (str l "\n")) (butlast lines)))]
                  (spit file (cut-line lines last-i n))
                  (props/reached! :single-line-torn (zero? last-i))
                  (props/reached! :multi-line-torn (pos? last-i))
                  (and (= (count lines) (dec (count states)))
                       (= (nth states last-i) (binding [*err* (java.io.StringWriter.)] (#'wf/current id)))
                       (= before (slurp file))
                       (= (nth states last-i) (#'wf/current id)))))))
          :reach #{:single-line-torn :multi-line-torn}))

(deftest property-a-torn-earlier-journal-line-stops-the-read
  (passes 60
          (prop/for-all [w (gen/elements workflows)
                         steps (gen/vector journal-step 1 15)
                         n gen/nat
                         m gen/nat]
            (with-wf-state
              (fn [cwd]
                (let [[id _] (run-steps! w cwd steps (fn [_ _]))
                      file (str (#'wf/journal-file id))
                      lines (str/split-lines (slurp file))
                      last-i (dec (count lines))]
                  (if (zero? last-i)
                    true
                    (let [cut-i (mod m last-i)
                          corrupt (cut-line lines cut-i n)]
                      (spit file corrupt)
                      (props/reached! :first-line-corrupt (zero? cut-i))
                      (props/reached! :middle-line-corrupt (pos? cut-i))
                      (try (#'wf/current id) false
                           (catch clojure.lang.ExceptionInfo e
                             (and (str/includes? (ex-message e) "journal corrupt")
                                  (= corrupt (slurp file)))))))))))
          :reach #{:first-line-corrupt :middle-line-corrupt}))

(defn- mail-id [i] (model/message-id (str "o" i)))

(def ^:private mailbox-op
  (gen/one-of [(gen/tuple (gen/return :send) (gen/choose 1 12) gen/string (gen/elements [nil "steer"]))
               (gen/tuple (gen/return :ack) (gen/choose 1 12))]))

(defn- expected-mail-msg [i text kind]
  (cond-> {:id (mail-id i) :text (if (str/blank? text) "" text)}
    kind (assoc :kind kind)))

(deftest property-the-mailbox-holds-what-was-sent-and-not-taken-one-per-id-oldest-first
  (passes 100
          (prop/for-all [ops (gen/vector mailbox-op 0 30)]
            (with-temp-dir
              (fn [root]
                (loop [[[op i text kind] & more] ops held (sorted-map)]
                  (cond
                    (not= (vec (vals held)) (or (inbox/pending root) [])) false
                    (not= (set (keys held)) (set (filter #(inbox/waiting-since root (mail-id %)) (range 1 13)))) false
                    (nil? op) true
                    (= :send op) (let [expected (expected-mail-msg i text kind)
                                       sent (inbox/send! root text nil (cond-> {:message-id (mail-id i)} kind (assoc :kind kind)))]
                                   (props/reached! :overwrite-existing-id (contains? held i))
                                   (props/reached! :steer-kind (= "steer" kind))
                                   (if (= expected sent)
                                     (recur more (assoc held i expected))
                                     false))
                    :else (do (props/reached! :ack-present (contains? held i))
                              (props/reached! :ack-absent (not (contains? held i)))
                              (inbox/ack! {:root root} (mail-id i))
                              (recur more (dissoc held i))))))))
          :reach #{:overwrite-existing-id :steer-kind :ack-present :ack-absent}))

(defn- mail-session
  "What take-mail! and record! read of a session on conversation DIR, as a
  session that has just started there holds it."
  [dir]
  (atom {:dir dir :messages (transcript/load-messages dir) :taken {} :code-lock (Object.)}))

(defn- times-held
  "How many of conversation DIR's messages hold mailbox message I."
  [dir i]
  (count (filter #(re-find (re-pattern (str "\\[(Mail|Steering) " (mail-id i) "\\]")) (:content %))
                 (transcript/load-messages dir))))

(def ^:private gen-delivery-ops
  "One case's sends, takes, records and crashes, each case with its own
  weights (0 to 6 each), so some cases crash often between a take and its
  record, and others build up a backlog with no takes at all."
  (gen/let [[ws wt wr wc] (gen/vector (gen/choose 0 6) 4)
            n (gen/choose 0 40)]
    (let [table (filter (comp pos? first) [[ws (gen/tuple (gen/return :send) (gen/choose 1 5))]
                                           [wt (gen/return [:take])]
                                           [wr (gen/return [:record])]
                                           [wc (gen/return [:crash])]])]
      (if (seq table) (gen/vector (gen/frequency table) 0 n) (gen/return [])))))

(defn- deliver!
  "Apply delivery OP to [session texts], where texts are the mail the session
  took and has not recorded yet. A crash loses them and the session's memory."
  [dir [s texts] [op i]]
  (case op
    :send (do (inbox/send! dir (str "text " i) nil (cond-> {:message-id (mail-id i)} (odd? i) (assoc :kind "steer")))
              [s texts])
    :take [s (if-let [text (session/take-mail! s)]
               (do (props/reached! :taken-again-after-a-crash (some #(str/includes? text %) (:lost @s)))
                   (conj texts text))
               texts)]
    :record (if-let [text (first texts)]
              (do (session/record! s {:role "user" :content text}) [s (subvec texts 1)])
              [s texts])
    :crash (do (props/reached! :crash-lost-taken-mail (seq texts))
               [(doto (mail-session dir) (swap! assoc :lost (keep #(second (re-find #"\[(?:Mail|Steering) ([^\]]+)\]" %)) texts))) []])))

(deftest property-a-session-reads-each-mailbox-message-once-across-resends-and-crashes
  (passes 100
          (prop/for-all [ops gen-delivery-ops]
            (with-temp-dir
              (fn [dir]
                (let [sent (set (keep (fn [[op i]] (when (= :send op) i)) ops))
                      step (fn [state op]
                             (let [state (deliver! dir state op)]
                               (if (every? #(<= (times-held dir %) 1) sent) state (reduced nil))))
                      state (reduce step [(mail-session dir) []] ops)
                      caught-up (some-> state (step [:take]) (as-> st (reduce step st (repeat (count sent) [:record]))))]
                  (and caught-up
                       (every? #(= 1 (times-held dir %)) sent)
                       (empty? (inbox/pending dir))
                       (nil? (session/take-mail! (first caught-up))))))))
          :reach #{:crash-lost-taken-mail :taken-again-after-a-crash}))

(def ^:private checkpoint-namespaces '[user harness.one harness.two])
(def ^:private checkpoint-names '[harness-a harness-b harness-c])

(def ^:private checkpoint-form
  (gen/frequency [[3 (gen/tuple (gen/return :def) (gen/elements checkpoint-names) gen/small-integer)]
                  [2 (gen/tuple (gen/return :def-lit) (gen/elements checkpoint-names) gen/small-integer)]
                  [2 (gen/tuple (gen/return :defonce) (gen/elements checkpoint-names) gen/small-integer)]
                  [2 (gen/tuple (gen/return :defn) (gen/elements checkpoint-names) gen/small-integer)]
                  [2 (gen/tuple (gen/return :defn-) (gen/elements checkpoint-names) gen/small-integer)]
                  [1 (gen/tuple (gen/return :expr) (gen/elements checkpoint-names) gen/small-integer)]
                  [2 (gen/tuple (gen/return :in-ns) (gen/elements checkpoint-namespaces))]]))

(defn- form-source [[kind a b]]
  (case kind
    :def (str "(def " a " " b ")")
    ;; Expression whose readable literal value is computed by with-literals
    :def-lit (str "(def " a " (+ " b " 100))")
    :defonce (str "(defonce " a " " b ")")
    :defn (str "(defn " a " [] " b ")")
    :defn- (str "(defn- " a " [] " b ")")
    ;; Non-definition side-effecting expression that must NOT be journaled
    :expr (str "(+ 1 " b ")")
    :in-ns (str "(in-ns '" a ")")))

(defn- journal-evaluations!
  "Journal each of EVALUATIONS, a vector of forms, to PATH as the session does
  after evaluating it, the REPL staying in the namespace the last one left.
  Stubs repl/call to supply post-evaluation readable literals (as snapshot-code does).
  Returns the value each [namespace name] should have afterwards."
  [path evaluations]
  (first
   (reduce (fn [[values ns] forms]
             (let [[next-values next-ns snap-keys]
                   (reduce (fn [[values ns snaps] [kind a b]]
                             (case kind
                               :in-ns [values a snaps]
                               :expr [values ns snaps]
                               :def-lit [(assoc values [ns a] (+ b 100)) ns (conj snaps [ns a])]
                               :defonce (if (contains? values [ns a])
                                          [values ns (conj snaps [ns a])]
                                          [(assoc values [ns a] b) ns (conj snaps [ns a])])
                               [(assoc values [ns a] b) ns snaps]))
                           [values ns #{}]
                           forms)
                   lit-map (into {} (for [k snap-keys] [k (pr-str (get next-values k))]))]
               (with-redefs [repl/call (fn [& _] {:value lit-map})]
                 (checkpoint/record! path nil (str/join "\n" (map form-source forms)) ns))
               [next-values next-ns]))
           [{} 'user]
           evaluations)))

(defn- defined
  "The value of every checkpoint name that has one, by [namespace name]."
  []
  (into {} (for [n checkpoint-namespaces s checkpoint-names
                 :let [v (some-> (find-ns n) (ns-resolve s))]
                 :when v]
             [[n s] (if (fn? @v) (@v) @v)])))

(deftest property-a-checkpoint-replays-each-name-to-its-last-definition-in-its-namespace
  (passes 100
          (prop/for-all [evaluations (gen/vector (gen/vector checkpoint-form 1 5) 0 8)]
            (with-temp-dir
              (fn [dir]
                (let [path (str (fs/path dir "checkpoint.clj"))
                      values (journal-evaluations! path evaluations)
                      all-forms (mapcat identity evaluations)
                      kinds (set (map first all-forms))
                      saved (when (fs/exists? path) (slurp path))]
                  (props/reached! :def-literal-replaced (and (kinds :def-lit) saved (not (str/includes? saved "(+ "))))
                  (props/reached! :non-def-ignored (and (kinds :expr) (or (nil? saved) (not (str/includes? saved "(+ 1 ")))))
                  (props/reached! :defonce-used (kinds :defonce))
                  (props/reached! :defn-private-used (kinds :defn-))
                  (props/reached! :multi-ns (> (count (distinct (map first (keys values)))) 1))
                  (doseq [n checkpoint-namespaces s checkpoint-names]
                    (ns-unmap (create-ns n) s))
                  (when saved
                    (binding [*ns* (the-ns 'user)] (load-string saved)))
                  (and (= values (defined))
                       (= (count values) (count (when saved (checkpoint/definitions saved 'user)))))))))
          :reach #{:def-literal-replaced :non-def-ignored :defonce-used :defn-private-used :multi-ns}))

(def ^:private message
  (gen/let [role (gen/elements ["user" "assistant" "tool"])
            content gen/string
            calls (gen/vector (gen/hash-map :id gen/string-alphanumeric
                                            :function (gen/hash-map :name gen/string-alphanumeric :arguments gen/string))
                              0 2)]
    (cond-> {:role role :content content} (seq calls) (assoc :tool_calls calls))))

(def ^:private prompt
  (gen/hash-map :at gen/nat :model gen/string-alphanumeric :system gen/string :tool-description gen/string))

(deftest property-a-transcript-loads-back-what-was-appended-in-order
  (passes 100
          (prop/for-all [entries (gen/vector (gen/one-of [(gen/tuple (gen/return :message) message)
                                                          (gen/tuple (gen/return :prompt) prompt)])
                                             0 20)]
            (with-temp-dir
              (fn [tmp]
                (let [dir (str (fs/path tmp "conversation"))]
                  (props/reached! :has-messages (some #(= :message (first %)) entries))
                  (props/reached! :has-prompts (some #(= :prompt (first %)) entries))
                  (props/reached! :has-tool-calls (some #(and (= :message (first %)) (seq (:tool_calls (second %)))) entries))
                  (loop [[[kind entry] & more] entries messages [] prompts []]
                    (cond
                      (not= [messages prompts] [(transcript/load-messages dir) (transcript/load-prompts dir)]) false
                      (nil? kind) true
                      (= :message kind) (do (transcript/append! dir entry) (recur more (conj messages entry) prompts))
                      :else (do (transcript/append-prompt! dir entry) (recur more messages (conj prompts entry)))))))))
          :reach #{:has-messages :has-prompts :has-tool-calls}))
