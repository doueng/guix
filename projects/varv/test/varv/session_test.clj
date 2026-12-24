(ns varv.session-test
  (:require [varv.hermetic :as hermetic]
            [babashka.fs :as fs]
            [varv.session :as session]
            [varv.conversation :as conversation]
            [varv.transcript :as transcript]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]))

(use-fixtures :once hermetic/fixture)

(defn- reply [step]
  (cond (string? step) {:role "assistant" :content step}
        (vector? step) {:role "assistant" :content "" :tool_calls (vec (mapcat (comp :tool_calls reply) step))}
        :else {:role "assistant" :content ""
               :tool_calls [{:id (str "call-" (hash step)) :type "function"
                             :function {:name "clojure" :arguments (or (:raw step) (json/generate-string step))}}]}))

(defn- harness [init-src steps & [dir]]
  (let [dir (or dir (str (fs/create-temp-dir {:prefix "varv-test"})))
        init (str (fs/path dir "init.clj"))
        requests (atom [])
        events (atom [])
        script (atom steps)
        engine {:kind :loop
                :sample (fn [req {:keys [on-text]}]
                          (swap! requests conj req)
                          (let [s (first @script)
                                cut (and (map? s) (contains? s :cut))
                                usage (when (map? s) (:usage s))
                                s (cond cut (:cut s) (and (map? s) (:say s)) (:say s) :else s)]
                            (swap! script rest)
                            (when (= :overflow s)
                              (throw (ex-info "OpenRouter 400: maximum context length" {:overflow true})))
                            (when (and (map? s) (:throw s)) (throw (ex-info (:throw s) {})))
                            (when (string? s) (on-text s))
                            (cond-> {:message (reply (cond-> s (map? s) (dissoc :usage)))
                                     :usage usage}
                              cut (assoc :truncated true))))}
        s (session/new-session {:dir dir :init init :model "faux" :make-engine (constantly engine)
                                :emit #(swap! events conj %)})]
    (spit init init-src)
    (session/start-repl! s)
    {:s s :requests requests :events events :dir dir}))

(defn- tool-results [{:keys [s]}]
  (->> (:messages @s) (filter #(= "tool" (:role %))) (mapv :content)))

(defn- system-prompt [{:keys [requests]} n]
  (get-in @requests [n :messages 0 :content]))

(defn- stop! [{:keys [s]}] (session/close! s))

(deftest definitions-survive-across-turns
  (let [h (harness "" [{:code "(def x 41)"} "ok" {:code "(println :hi) (inc x)"} "ok"])]
    (session/prompt! (:s h) "define x")
    (session/prompt! (:s h) "use x")
    (stop! h)
    (is (= ["=> #'user/x" "out:\n:hi\n=> 42"] (tool-results h)))))

(deftest a-usage-limit-pauses-the-turn-instead-of-failing-it
  (let [h (harness "" [{:throw "Claude Code: You've hit your 5-hour limit · resets 3:20pm (Europe/London)"} "back"])
        s (:s h)]
    (is (= :end-turn (session/prompt! s "work")) "the front end sees a turn that ended, not an error")
    (let [{:keys [window until at text]} (:limit @s)]
      (is (= "5-hour" window))
      (is (and (integer? until) (< (System/currentTimeMillis) until (+ (System/currentTimeMillis) 86400000))))
      (is (integer? at))
      (is (str/includes? text "hit your 5-hour limit")))
    (is (some #(and (= :text (:type %)) (str/includes? (:text %) "Paused at the 5-hour limit until ")) @(:events h)))
    (is (some #(= "work" (:content %)) (:messages @s)) "the prompt stays in the transcript for the resume")
    (is (= :end-turn (session/prompt! s "[Resumed] continue")))
    (stop! h)
    (is (nil? (:limit @s)) "a turn that completes clears the limit")))

(deftest a-transient-failure-is-retried-then-given-up
  (let [h (harness "" [{:throw "Claude Code: API Error: 529 Overloaded"} "done"
                        {:throw "API Error: 429 rate_limit_error"} {:throw "API Error: 429 rate_limit_error"}])
        s (:s h)]
    (swap! s assoc :retry-delays [1])
    (is (= :end-turn (session/prompt! s "work")))
    (is (some #(str/starts-with? (str (:content %)) "[varv] The model request failed (Claude Code: API Error: 529 Overloaded)") (:messages @s)))
    (is (= "done" (:content (peek (:messages @s)))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"429" (session/prompt! s "again")) "one retry, then the failure stands")
    (stop! h)
    (is (nil? (:limit @s)))))

(deftest a-router-session-evaluates-only-in-the-sandbox
  (let [secret (str (fs/create-temp-file {:prefix "varv-secret"}))
        h (harness "" [{:code "(def x 41)"} "ok" {:code "(println :hi) (inc x)"} "ok"
                        {:code (str "(slurp " (pr-str secret) ")")} "ok"
                        {:code "(babashka.process/shell \"true\")"} "ok"])]
    (spit secret "hunter2")
    (swap! (:s h) assoc :sandbox? true)
    (doseq [p ["define" "use" "read" "run"]] (session/prompt! (:s h) p))
    (stop! h)
    (let [[defined used read ran] (tool-results h)]
      (is (= ["=> #'user/x" "out:\n:hi\n=> 42"] [defined used]))
      (is (str/includes? read "Unable to resolve symbol: slurp"))
      (is (not (str/includes? read "hunter2")))
      (is (str/includes? ran "babashka.process/shell")))
    (is (not (fs/exists? (fs/path (:dir @(:s h)) "checkpoint.clj"))) "raw Router code is never replayed into the REPL")))

(deftest a-turn-reports-its-call-result-and-text-as-events
  (let [h (harness "" [{:code "(+ 1 2)"} "three"])]
    (session/prompt! (:s h) "add")
    (stop! h)
    (is (= [[:tool-call "(+ 1 2)"] [:tool-result "=> 3" :completed] [:text "three"]]
           (for [{:keys [type code text status]} @(:events h)]
             (case type :tool-call [type code] :tool-result [type text status] :text [type text]))))))

(deftest a-truncated-call-is-healed-and-says-so
  (let [h (harness "" [{:code "(+ 20 (* 2 11)"} {:code "(def x (+ 1 2)\n(inc x)"} "done"])]
    (session/prompt! (:s h) "add")
    (stop! h)
    (let [[healed swallowed] (tool-results h)]
      (is (= "[auto-repair] Unbalanced delimiters: appended `)` to close the `(` opened at line 1, column 1. If that placement is wrong, resend the corrected text.\n=> 42"
             healed))
      (is (str/includes? swallowed "EOF while reading"))
      (is (not (str/includes? swallowed "auto-repair"))))))

(deftest a-failing-evaluation-reports-failed
  (let [h (harness "" [{:code "(/ 1 0)"} "done"])]
    (session/prompt! (:s h) "divide")
    (stop! h)
    (is (= :failed (:status (first (filter #(= :tool-result (:type %)) @(:events h))))))))

(deftest deadline-kills-the-repl-and-reloads-init
  (let [h (harness "(ns varv.env) (def manifest {:deadline-ms 500}) (def init-marker 7)"
                   [{:code "(def y 1)"} {:code "(loop [] (recur))"} {:code "[(resolve 'y) varv.env/init-marker]"} "ok"])
        start (System/currentTimeMillis)]
    (session/prompt! (:s h) "spin")
    (stop! h)
    (is (< (- (System/currentTimeMillis) start) 5000))
    (is (= ["=> #'user/y"
            "Timed out after 500 ms. The REPL process was killed and restarted, so init.clj was reloaded and 1 definition was restored from the checkpoint."
            "=> [#'user/y 7]"]
           (tool-results h)))))

(deftest a-restarted-repl-replays-the-checkpoint-without-redoing-work
  (let [h (harness "(ns varv.env) (def manifest {:deadline-ms 500})"
                   [{:code "(def t (System/currentTimeMillis)) (defn twice [x] (* 2 x)) (def dep (twice 4)) (def a (atom 0)) (println :setup) t"}
                    {:code "(intern 'user 'helper (fn [] 1)) (def uses-helper (partial helper))"}
                    {:code "(loop [] (recur))"}
                    {:code "[t (twice 5) dep @a (some-> (resolve 'uses-helper) bound?)]"}
                    "ok"])]
    (session/prompt! (:s h) "work")
    (stop! h)
    (let [[before _ restart after] (tool-results h)
          t (second (re-find #"=> (\d+)$" before))]
      (is (re-matches #"\d+" (str t)))
      (is (= (str "=> [" t " 10 8 0 false]") after) "the def keeps its value and the fn works again")
      (is (= (str "Timed out after 500 ms. The REPL process was killed and restarted, so init.clj was reloaded and 4 definitions were restored from the checkpoint."
                  " These failed on replay and were dropped: (def uses-helper (partial helper)) (Unable to resolve symbol: helper)")
             restart))
      (is (str/includes? (slurp (str (fs/path (:repl-dir @(:s h)) "checkpoint.clj"))) "(def dep 8)") "a readable value is stored as its literal"))))

(deftest an-unbounded-value-is-checkpointed-as-its-source-not-its-print
  (let [h (harness "(ns varv.env) (def manifest {:deadline-ms 500})"
                   [{:code "(def nats (range)) (def deep (reduce (fn [acc _] [acc]) :x (range 100))) (defn bad-print [] 1) (def huge (vec (range 20000))) :defined"}
                    {:code "(loop [] (recur))"}
                    {:code "[(take 3 nats) (count huge)]"}
                    "ok"])]
    (let [start (System/currentTimeMillis)]
      (session/prompt! (:s h) "work")
      (stop! h)
      (is (< (- (System/currentTimeMillis) start) 6000) "the snapshot did not wait out its cap"))
    (let [[defined restart after] (tool-results h)
          file (slurp (str (fs/path (:repl-dir @(:s h)) "checkpoint.clj")))]
      (is (= "=> :defined" defined))
      (is (str/includes? restart "4 definitions were restored") restart)
      (is (= "=> [(0 1 2) 20000]" after))
      (is (str/includes? file "(def nats (range))") "an infinite seq keeps its source")
      (is (str/includes? file "(def huge (vec (range 20000)))") "a value past the literal cap keeps its source"))))

(deftest definitions-replay-into-the-namespace-they-were-made-in
  (let [h (harness "(ns varv.env) (def manifest {:deadline-ms 500})"
                   [{:code "(ns foo) (def v (+ 1 2)) (defn f [] v)"}
                    {:code "(def w (* 2 v)) (in-ns 'user) (def v :user)"}
                    {:code "(loop [] (recur))"}
                    {:code "[foo/v (foo/f) foo/w v (str *ns*)]"}
                    "ok"])]
    (session/prompt! (:s h) "work")
    (stop! h)
    (let [file (slurp (str (fs/path (:repl-dir @(:s h)) "checkpoint.clj")))]
      (is (= "=> [3 3 6 :user \"user\"]" (last (tool-results h))) (pr-str (tool-results h)))
      (is (str/includes? file "(def v 3)") "the literal was found in foo, not user")
      (is (str/includes? file "(def w 6)"))
      (is (str/includes? file "(in-ns 'user)\n\n(def v :user)") "the file switches back for user's v"))))

(deftest the-checkpoint-is-written-before-the-result-reaches-the-model
  (let [h (harness "" [{:code "(defn helper [x] (inc x))"} "ok"])
        checkpoint (str (fs/path (:dir h) "checkpoint.clj"))
        seen (atom [])]
    (swap! (:s h) update :emit (fn [emit] (fn [e]
                                           (when (= :tool-result (:type e))
                                             (swap! seen conj (when (fs/exists? checkpoint) (slurp checkpoint))))
                                           (emit e))))
    (session/prompt! (:s h) "define")
    (stop! h)
    (is (= ["(defn helper [x] (inc x))"] @seen) "the journal held the definition when the result event fired")))

(deftest a-second-restart-restores-the-same-definitions-once
  (let [h (harness "(ns varv.env) (def manifest {:deadline-ms 500})"
                   [{:code "(def a 1) (defn f [] a)"} {:code "(loop [] (recur))"} {:code "(loop [] (recur))"}
                    {:code "[a (f)]"} "ok"])]
    (session/prompt! (:s h) "work")
    (stop! h)
    (let [results (tool-results h)]
      (is (= "=> [1 1]" (last results)) (pr-str results))
      (is (= 2 (count (filter #(str/includes? % "2 definitions were restored") results))))
      (is (= "(def a 1)\n\n(defn f [] a)" (slurp (str (fs/path (:dir h) "checkpoint.clj")))) "replaying did not duplicate entries"))))

(deftest a-checkpoint-that-does-not-read-is-quarantined-not-emptied
  (let [dir (str (fs/create-temp-dir {:prefix "varv-test"}))
        _ (spit (str (fs/path dir "checkpoint.clj")) "(def x 1)\n\n(def y (+ 1")
        h (harness "" [{:code "(def z 3)"} "ok"] dir)]
    (is (= {:quarantined (str (fs/path dir "checkpoint.clj.failed")) :error "it does not read as Clojure"}
           (:checkpoint @(:s h))))
    (session/prompt! (:s h) "define")
    (stop! h)
    (is (= "(def x 1)\n\n(def y (+ 1" (slurp (str (fs/path dir "checkpoint.clj.failed")))) "the damaged file is kept for inspection")
    (is (= "(def z 3)" (slurp (str (fs/path dir "checkpoint.clj")))) "a fresh checkpoint starts after it")))

(deftest a-restart-with-nothing-defined-says-definitions-are-gone
  (let [h (harness "(ns varv.env) (def manifest {:deadline-ms 500})" [{:code "(loop [] (recur))"} "ok"])]
    (session/prompt! (:s h) "spin")
    (stop! h)
    (is (= ["Timed out after 500 ms. The REPL process was killed and restarted, so live definitions are gone and init.clj was reloaded."]
           (tool-results h)))))

(deftest job-wait-moves-the-deadline-instead-of-timing-out
  ;; Only what the deadline is about runs under the short one: starting a job
  ;; takes longer than that on a loaded machine. The job ends when told to, so
  ;; no order of events depends on how fast the machine is.
  (let [dir (str (fs/create-temp-dir {:prefix "varv-test"}))
        go (str (fs/path dir "go"))
        h (harness (str "(load-file " (pr-str hermetic/init-file) ")")
                   [{:code (str "(def j (job " (pr-str (str "for _ in $(seq 3000); do [ -e " go " ] && break; sleep 0.1; done; echo finished")) "))"
                                " (intern 'varv.env 'manifest {:deadline-ms 3000}) :short")}
                    {:code "(select-keys (job-wait j 500) [:done?])"}
                    {:code (str "(p/process \"bash\" \"-c\" " (pr-str (str "sleep 5; : > " go)) ") (select-keys (job-wait j) [:done? :tail])")}
                    {:code "(loop [] (recur))"}
                    "ok"]
                   dir)]
    (session/prompt! (:s h) "wait")
    (stop! h)
    (let [[_ short waited spin] (tool-results h)]
      (is (= "=> {:done? false}" short) "the positional wait is honoured and stops early")
      (is (= "=> {:done? true, :tail \"finished\"}" waited) "a wait 2 s longer than the deadline is not cut off")
      (is (str/starts-with? spin "Timed out after 3000 ms.") "an evaluation that does not wait keeps its deadline")
      (is (not (fs/exists? (conversation/file dir :deadline))) "the wait's later deadline did not carry over to the next evaluation"))))

(deftest an-unresolved-symbol-gets-similar-names-from-the-env
  (let [init hermetic/init-file
        h (harness (str "(load-file " (pr-str init) ")")
                   [{:code "(read-lines-str \"x\")"} {:code "(str/joinn [1])"} {:code "(qqqqqq)"} "ok"])]
    (session/prompt! (:s h) "go")
    (stop! h)
    (let [[guess aliased none] (tool-results h)]
      (is (str/includes? guess "\n[varv] Similar names: read-lines, "))
      (is (str/ends-with? aliased "[varv] Similar names: str/join"))
      (is (not (str/includes? none "Similar names"))))))

(deftest redefined-manifest-changes-the-next-system-prompt
  (let [h (harness "" [{:code "(intern (create-ns 'varv.env) 'manifest (fn [] {:system \"Speak like a pirate.\"}))"} "arr"])]
    (session/prompt! (:s h) "go")
    (stop! h)
    (is (= "Speak like a pirate." (system-prompt h 1)))))

(deftest the-transcript-records-each-distinct-system-prompt-once
  (let [h (harness "(ns varv.env) (def manifest {:system \"Be brief.\"})"
                   [{:code "(+ 1 1)"} {:code "(intern (create-ns 'varv.env) 'manifest {:system \"Be loud.\"})"} "OK"])]
    (session/prompt! (:s h) "go")
    (stop! h)
    (is (= [[1 "faux" "Be brief."] [5 "faux" "Be loud."]]
           (map (juxt :at :model :system) (varv.transcript/load-prompts (:dir h)))))))

(deftest invalid-manifest-falls-back-and-says-why
  (let [h (harness "(ns varv.env) (def manifest {:deadline-ms \"soon\" :system \"Custom.\"})" ["ok"])]
    (session/prompt! (:s h) "go")
    (stop! h)
    (is (= "Custom.\n\n[varv] varv.env/manifest is invalid, so these defaults apply:\n:deadline-ms must be a positive integer, got \"soon\""
           (system-prompt h 0)))))

(deftest interrupt-kills-evaluation-and-ends-the-turn
  (let [h (harness "" [{:code "(println :before) (Thread/sleep 60000)"} "not reached"])]
    (future (Thread/sleep 1000) (session/interrupt! (:s h)))
    (is (= :cancelled (session/prompt! (:s h) "sleep")))
    (stop! h)
    (is (str/starts-with? (first (tool-results h)) "The user interrupted the evaluation."))
    (is (= 1 (count @(:requests h))))))

(deftest expand-prompt-rewrites-input-and-can-answer-directly
  (let [h (harness "(ns varv.env)
                     (defn expand-prompt [{:keys [text first?]}]
                       (cond (= text \"/ping\") {:reply \"pong\"}
                             first? (str \"FIRST \" text)))"
                   ["one" "two"])]
    (session/prompt! (:s h) "hello")
    (session/prompt! (:s h) "/ping")
    (session/prompt! (:s h) "again")
    (stop! h)
    (is (= ["FIRST hello" "again"] (->> (:messages @(:s h)) (filter #(= "user" (:role %))) (map :content))))
    (is (= "pong" (:text (nth (filter #(= :text (:type %)) @(:events h)) 1))))))

(deftest commands-run-without-the-model
  (let [h (harness "" [])]
    (session/prompt! (:s h) "/port")
    (stop! h)
    (is (= (str "nREPL 127.0.0.1:" (:port (:repl @(:s h)))) (:text (first @(:events h)))))
    (is (= 0 (count @(:requests h))))))

(deftest an-unknown-command-is-an-error-but-a-path-is-a-prompt
  (let [h (harness "(ns varv.env) (defn commands [] [{:name \"new\" :description \"Start fresh.\"}])"
                   ["looked"])]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^Unknown command /nope\. /help lists commands\.$"
                          (session/prompt! (:s h) "/nope with args")))
    (session/prompt! (:s h) "/tmp/x is broken")
    (session/prompt! (:s h) "/help")
    (stop! h)
    (is (= ["/tmp/x is broken"] (map :content (filter #(= "user" (:role %)) (:messages @(:s h))))))
    (is (= 1 (count @(:requests h))))
    (is (str/ends-with? (last (map :text @(:events h))) "/usage  Show subscription limits and spend.\n/new  Start fresh."))))

(defn- texts [{:keys [events]}]
  (->> @events (filter #(= :text (:type %))) (mapv :text)))

(deftest resume-lists-and-continues-another-conversation
  (let [root (fs/create-temp-dir {:prefix "varv-conversations"})
        old (str (fs/path root "20260101-000000-000"))
        current (str (fs/create-dirs (fs/path root "20261020-000000-000")))
        _ (spit (str (fs/path (fs/create-dirs old) "messages.jsonl"))
                (str (json/generate-string {:role "user" :content "<skill name=\"poteto-mode\">\nrules\n</skill>\n\nfix the bug"}) "\n"
                     (json/generate-string {:role "assistant" :content "Fixed it."}) "\n"))
        _ (spit (str (fs/path old "checkpoint.clj")) "(def kept 7)")
        h (harness "" [{:code "kept"} "continuing"] current)]
    (session/prompt! (:s h) "/resume")
    (session/prompt! (:s h) "/resume nope")
    (session/prompt! (:s h) "/resume last")
    (session/prompt! (:s h) "go on")
    (stop! h)
    (is (= ["20260101-000000-000  2 messages  fix the bug\n/resume ID or /resume last continues one."
            "No such conversation. /resume lists them."
            ""
            "continuing"]
           (texts h)))
    (is (= ["Fixed it."
            "[varv] This conversation resumed in a new REPL, so init.clj was reloaded and 1 definition was restored from the checkpoint.\n\ngo on"
            ""
            "=> 7"
            "continuing"]
           (->> (fs/read-all-lines (str (fs/path old "messages.jsonl")))
                (drop 1)
                (mapv #(:content (json/parse-string % true))))))
    (is (= ["system" "user" "assistant" "user"] (mapv :role (get-in @(:requests h) [0 :messages]))))
    (is (fs/exists? (fs/path current "repl.port")))
    (is (not (fs/exists? (fs/path old "repl.port"))))))

(defn- continuation-notice [old-dir n]
  (str "[varv] This is a continuation session. The previous session ended because its context filled up. "
       "Its transcript has " n " messages, one JSON object per line with role, content and tool_calls, in "
       old-dir "/messages.jsonl. "
       "Get context from it only as you need it, during the session, rather than reading it all up front. "
       "It can start with a link to an earlier session. "
       "The REPL kept running, so live definitions remain."))

(def ^:private mid-turn-note
  " It ended in the middle of a turn, so read its last user request and its latest messages, then carry on with that work.")

(defn- recorded [dir]
  (mapv :content (transcript/load-messages dir)))

(deftest a-full-context-continues-in-a-new-conversation-at-the-next-prompt
  (let [h (harness "(ns varv.env) (def manifest {:rollover-at-tokens 1000})
                    (defn expand-prompt [{:keys [text first?]}] (when first? (str \"FIRST \" text)))"
                   [{:code "(def x 41)"} {:say "full" :usage {:input 1000}} {:code "(inc x)"} "second"])
        old (:dir h)]
    (session/prompt! (:s h) "hello")
    (session/prompt! (:s h) "next")
    (stop! h)
    (let [new-dir (:dir @(:s h))
          notice (str (continuation-notice old 4) "\n\nnext")]
      (is (not= old new-dir))
      (is (= "(def x 41)" (slurp (str (fs/path new-dir "checkpoint.clj")))) "the continuation keeps the checkpoint")
      (is (= ["FIRST hello" "" "=> #'user/x" "full"] (recorded old)))
      (is (= notice (first (recorded new-dir))))
      (is (= notice (get-in @(:requests h) [2 :messages 1 :content])))
      (is (= 2 (count (get-in @(:requests h) [2 :messages]))))
      (is (= "=> 42" (peek (tool-results h))))
      (is (= new-dir (conversation/continuation old))))))

(deftest a-full-context-mid-turn-continues-the-work-in-a-new-conversation
  (let [h (harness "(ns varv.env) (def manifest {:rollover-at-tokens 1000})"
                   [{:code "(+ 1 2)" :usage {:input 1000}} "finished"])
        old (:dir h)]
    (is (= :end-turn (session/prompt! (:s h) "go")))
    (stop! h)
    (is (= ["go" "" "=> 3"] (recorded old)))
    (is (= [(str (continuation-notice old 3) mid-turn-note) "finished"] (recorded (:dir @(:s h)))))
    (is (= 1 (count (filter #(str/includes? % "continues in conversation") (texts h)))))))

(deftest context-below-the-limit-stays-in-the-conversation
  (let [h (harness "(ns varv.env) (def manifest {:rollover-at-tokens 1000})"
                   [{:say "one" :usage {:input 999}} "two"])]
    (session/prompt! (:s h) "a")
    (session/prompt! (:s h) "b")
    (stop! h)
    (is (= (:dir h) (:dir @(:s h))))
    (is (= ["a" "one" "b" "two"] (recorded (:dir h))))))

(deftest a-model-window-below-the-limit-rolls-over-before-it-fills
  (let [h (harness "" [{:say "one" :usage {:input 800 :size 1000}} "two"])]
    (session/prompt! (:s h) "a")
    (session/prompt! (:s h) "b")
    (stop! h)
    (is (= ["a" "one"] (recorded (:dir h))))
    (is (= "two" (peek (recorded (:dir @(:s h))))))))

(deftest an-overflowing-request-continues-in-a-new-conversation-and-retries-once
  (let [h (harness "" ["answer" :overflow "after"])]
    (session/prompt! (:s h) "hello")
    (is (= :end-turn (session/prompt! (:s h) "next")))
    (stop! h)
    (is (= ["hello" "answer" "next"] (recorded (:dir h))))
    (is (= [(str (continuation-notice (:dir h) 3) mid-turn-note) "after"] (recorded (:dir @(:s h)))))))

(deftest a-router-continuation-points-at-the-event-log-and-quotes-its-last-request
  (let [h (harness "" ["answer" {:say "working" :usage {:input 800 :size 1000}} "after"])
        old (:dir h)]
    (swap! (:s h) assoc :sandbox? true)
    (session/prompt! (:s h) "hello")
    (session/prompt! (:s h) "[Mail o9] start T3 on the flake")
    (session/prompt! (:s h) "next")
    (stop! h)
    (let [notice (first (recorded (:dir @(:s h))))]
      (is (not= old (:dir @(:s h))) "the Router rolled over")
      (is (not (str/includes? notice "messages.jsonl")) "the sandbox cannot read the old transcript, so the notice does not point at it")
      (is (every? #(str/includes? notice %) ["(super-events {:after seq})" "(super-threads)" "(super-thread id)"]))
      (is (str/includes? notice "Your last user message, copied from the old transcript: [Mail o9] start T3 on the flake")))))

(deftest sandbox-spill-gives-a-filter-hint-not-read-lines
  (let [s (session/new-session {:dir (str (fs/create-temp-dir {:prefix "varv-spill"}))
                                :model "script/unused" :make-engine (constantly nil) :sandbox? true})
        normal (session/new-session {:dir (str (fs/create-temp-dir {:prefix "varv-spill-n"}))
                                     :model "script/unused" :make-engine (constantly nil)})
        big (apply str (repeat 200 "abcdefghij"))
        sb-out (session/spill! s "c1" big 100)
        n-out (session/spill! normal "c1" big 100)]
    (is (str/includes? sb-out "Your sandbox cannot read files"))
    (is (not (str/includes? sb-out "read-lines")))
    (is (str/includes? n-out "Read parts with read-lines."))))

(deftest a-chain-search-reaches-every-transcript-of-the-rollovers
  (let [root (str (fs/create-temp-dir {:prefix "varv-chain"}))
        first-dir (str (fs/path root "first"))
        _ (transcript/append! first-dir {:role "user" :content "[T1 brief for W1] Fix the Flaky test"})
        _ (transcript/append! first-dir {:role "assistant" :content "" :tool_calls [{:id "c" :function {:name "clojure" :arguments "{\"code\":\"($ \\\"snabb test flaky\\\")\"}"}}]})
        second-dir (conversation/continue! first-dir "second")
        _ (transcript/append! second-dir {:role "user" :content "[varv] This is a continuation session."})
        third-dir (conversation/continue! second-dir "third")
        _ (transcript/append! third-dir {:role "assistant" :content "still flaky"})
        hits (transcript/search-chain third-dir "flaky")]
    (is (= [[1 3 0 "user"] [1 3 1 "assistant"] [3 3 0 "assistant"]] (mapv (juxt :session :sessions :index :role) hits))
        "from the latest session it finds the brief and the tool call in the first, oldest first, ignoring case")
    (is (= first-dir (:dir (first hits))))
    (is (= 26 (:at (first hits))) "it says where the match starts")
    (is (= [[1 0]] (mapv (juxt :session :index) (transcript/search-chain second-dir "Flaky"))) "a capital makes a string pattern match case")
    (is (= 1 (count (transcript/search-chain first-dir #"W\d"))) "a regex works as given")))

(deftest resuming-an-old-conversation-lands-on-its-continuation
  (let [root (str (fs/create-temp-dir {:prefix "varv-root"}))
        old (str (fs/path root "old"))
        current (str (fs/create-dirs (fs/path root "current")))
        h (harness "" ["hi" "back"] current)
        _ (transcript/append! old {:role "user" :content "before"})
        new-dir (conversation/continue! old "new")]
    (transcript/append! new-dir {:role "user" :content "after"})
    (session/prompt! (:s h) "/resume old")
    (stop! h)
    (is (= new-dir (:dir @(:s h))))
    (is (= ["after"] (mapv :content (:messages @(:s h)))))))

(deftest resume-last-skips-conversations-that-continued-elsewhere
  (let [root (str (fs/create-temp-dir {:prefix "varv-root"}))
        current (str (fs/create-dirs (fs/path root "3-current")))
        predecessor (str (fs/path root "2-predecessor"))
        other (str (fs/path root "1-other"))
        h (harness "" [] current)]
    (transcript/append! other {:role "user" :content "other"})
    (transcript/append! predecessor {:role "user" :content "before"})
    (conversation/continue! predecessor "3-current")
    (transcript/append! current {:role "user" :content "after"})
    (is (str/starts-with? (do (session/prompt! (:s h) "/resume") (peek (texts h))) "1-other  1 messages"))
    (session/prompt! (:s h) "/resume last")
    (stop! h)
    (is (= other (:dir @(:s h))))))

(deftest render-elides-the-middle-of-long-output
  (is (= "out\n[... 9 chars elided ...]\nhij" (session/render {:out "abcdefghij"} 6))))

(deftest long-output-is-saved-and-the-result-names-the-file
  (let [h (harness "(ns varv.env) (def manifest {:max-output-chars 40})"
                   [{:code "(apply str (range 100))"} "ok"])]
    (session/prompt! (:s h) "count")
    (stop! h)
    (let [[result] (tool-results h)
          path (second (re-find #"saved to (\S+)\. " result))]
      (is (str/starts-with? result "[varv] Full output ("))
      (is (str/starts-with? path (str (:dir h) "/outputs/")))
      (is (= (str "=> " (pr-str (apply str (range 100)))) (slurp path)))
      (is (str/includes? result "chars elided")))))

(deftest short-output-writes-no-file
  (let [h (harness "" [{:code "(+ 1 2)"} "ok"])]
    (session/prompt! (:s h) "add")
    (stop! h)
    (is (= ["=> 3"] (tool-results h)))
    (is (not (fs/exists? (fs/path (:dir h) "outputs"))))))

(deftest a-call-cut-off-by-the-output-limit-does-not-run
  (let [h (harness "" [{:cut [{:code "(def ran 1)"} {:raw "{\"code\": \"(def cut (+ 1"}]} {:code "[ran (resolve 'cut)]"} "ok"])]
    (session/prompt! (:s h) "go")
    (stop! h)
    (let [results (tool-results h)]
      (is (= "=> #'user/ran" (first results)))
      (is (= session/cut-off-call (second results)))
      (is (= "=> [1 nil]" (nth results 2))))
    (is (= "{}" (-> (filter :tool_calls (:messages @(:s h))) first :tool_calls second :function :arguments)))))

(deftest a-reply-cut-off-by-the-output-limit-tells-the-user
  (let [h (harness "" [{:cut "Here is the start of"}])]
    (session/prompt! (:s h) "explain")
    (stop! h)
    (is (some #(and (= :text (:type %)) (str/includes? (:text %) "output limit")) @(:events h)))
    (is (= "Here is the start of" (:content (last (:messages @(:s h))))))))

(defn- sent [{:keys [requests]}]
  (mapv #(vec (rest (:messages %))) @requests))

(deftest every-request-extends-the-previous-one-so-the-cache-hits
  (let [h (harness ""
                   [{:code "(apply str (repeat 50 \"x\"))"} "ok" {:code "(apply str (repeat 50 \"y\"))"} "ok"])]
    (session/prompt! (:s h) "one")
    (session/prompt! (:s h) "two")
    (stop! h)
    (is (= 4 (count (sent h))))
    (doseq [[a b] (partition 2 1 (sent h))]
      (is (= a (subvec b 0 (count a)))))
    (is (= "medium" (:effort (first @(:requests h)))))))

(deftest requests-are-classified-as-cache-hits-and-misses
  (let [h (harness "" [{:code "1" :usage {:input 1000 :cached 0 :written 1000 :output 5 :size 200000}}
                       {:code "2" :usage {:input 1100 :cached 1000 :written 100 :output 5 :cost 0.01}}
                       {:code "3" :usage {:input 1200 :cached 100 :output 5}}
                       "done"])]
    (session/prompt! (:s h) "go")
    (stop! h)
    (let [usage (filter #(= :usage (:type %)) @(:events h))]
      (is (= [:cold :hit :miss] (map (comp :cache :request) usage)))
      (is (= [1 2 3] (map (comp :n :request) usage)))
      (is (= [1000 1100 1200] (map :used usage)))
      (is (= [200000 200000 200000] (map :size usage))))
    (is (= {:requests 3 :input 3300 :cached 1100 :written 1100 :output 15 :thinking 0 :cost 0.01
            :misses [{:n 3 :ratio (/ 100.0 1200) :input 1200}]}
           (:turn-usage @(:s h))))
    (is (= 0.01 (:spent @(:s h))))))

(deftest a-long-quiet-turn-gets-one-reminder-in-a-tool-result
  (let [steps (conj (vec (for [i (range 6)] {:code (str i)})) "done")
        h (harness "" steps)]
    (session/prompt! (:s h) "go")
    (stop! h)
    (let [results (tool-results h)]
      (is (= (str "=> 4\n\n" session/quiet-reminder) (nth results 4)))
      (is (= ["=> 0" "=> 1" "=> 2" "=> 3" "=> 5"] (map results [0 1 2 3 5]))))))

(deftest a-text-reply-to-the-reminder-does-not-end-unfinished-work
  (let [steps (-> (vec (for [i (range 5)] {:code (str i)}))
                  (conj "Still waiting on the job." {:code "(+ 1 1)"} "done"))
        h (harness "" steps)]
    (session/prompt! (:s h) "go")
    (stop! h)
    (is (= "=> 2" (last (tool-results h))) "the work after the status sentence still runs")
    (is (= "done" (:content (last (:messages @(:s h))))))))

(deftest closing-an-unused-session-removes-its-folder
  (let [root (str (fs/create-temp-dir {:prefix "varv-conversations"}))
        session-in (fn [id] (session/new-session {:dir (str (fs/path root id)) :model "faux"
                                                  :make-engine (constantly {:kind :loop :sample (fn [_ _] {:message {:role "assistant" :content "hi"}})})}))
        unused (session-in "unused")
        used (session-in "used")]
    (session/start-repl! unused)
    (is (fs/exists? (fs/path root "unused" "repl.port")))
    (session/close! unused)
    (is (not (fs/exists? (fs/path root "unused"))))
    (session/start-repl! used)
    (session/prompt! used "hello")
    (session/close! used)
    (is (fs/exists? (fs/path root "used" "messages.jsonl")))))

(defn- untag "TEXT with mail tags' message ids removed." [text] (str/replace (str text) #"\[(Steering|Mail) [^\]]+\]" "[$1]"))

(deftest mail-arriving-during-evaluation-reaches-the-next-model-request
  (let [h (harness "" [{:code "(Thread/sleep 250) :finished"} "done"])
        s (:s h)
        turn (future (session/prompt! s "start"))]
    (try
      (loop [n 0]
        (when (and (< n 100) (not (:evaluating @s))) (Thread/sleep 5) (recur (inc n))))
      (is (:evaluating @s))
      (varv.inbox/send! (:dir h) "ordinary note")
      (Thread/sleep 2)
      (varv.inbox/send! (:dir h) "[Steering] use the small build" nil {:kind :steer})
      (Thread/sleep 2)
      (varv.inbox/send! (:dir h) "[Reply] Keep the alias?: No")
      (is (= :end-turn (deref turn 10000 :timeout)))
      (let [handed "[Mail] ordinary note\n\n[Steering] use the small build\n\n[Mail] [Reply] Keep the alias?: No\n\n=> :finished"]
        (is (= [handed] (map untag (tool-results h))))
        (is (= handed (untag (get-in @(:requests h) [1 :messages 3 :content]))) "all three reach the next model call"))
      (is (= [] (varv.inbox/pending (:dir h))) "and their files are gone")
      (is (nil? (session/take-mail! s)))
      (finally (stop! h)))))

(deftest a-wake-hands-the-waiting-mail-to-the-model-and-an-empty-one-does-nothing
  (let [h (harness "" ["done"])
        s (:s h)]
    (try
      (is (= :end-turn (session/prompt! s session/mail-wake)))
      (is (empty? @(:requests h)) "no mail, no model call")
      (is (empty? (:messages @s)) "and nothing in the transcript")
      (varv.inbox/send! (:dir h) "[Reply] Keep the alias?: No")
      (is (= :end-turn (session/prompt! s session/mail-wake)))
      (is (= "[Mail] [Reply] Keep the alias?: No" (untag (get-in @(:requests h) [0 :messages 1 :content]))) "the mail is the whole prompt")
      (is (= [] (varv.inbox/pending (:dir h))))
      (finally (stop! h)))))

(deftest steering-survives-until-the-next-turn-without-a-tool
  (let [h (harness "" ["done"])]
    (try
      (varv.inbox/send! (:dir h) "[Steering] keep the old flag" nil {:kind :steer})
      (is (= :end-turn (session/prompt! (:s h) "continue")))
      (is (= "[Steering] keep the old flag\n\ncontinue"
             (untag (get-in @(:requests h) [0 :messages 1 :content]))))
      (is (= [] (varv.inbox/pending (:dir h))))
      (finally (stop! h)))))

(deftest steering-is-not-acked-until-its-transcript-write-succeeds
  (let [h (harness "" ["done"])
        s (:s h)]
    (try
      (varv.inbox/send! (:dir h) "[Steering] keep this through a crash" nil {:kind :steer})
      (with-redefs [varv.transcript/append! (fn [& _] (throw (ex-info "disk failed" {})))]
        (is (thrown-with-msg? Exception #"disk failed" (session/prompt! s "start"))))
      (is (= ["[Steering] keep this through a crash"] (mapv :text (varv.inbox/pending (:dir h)))))
      (is (= :end-turn (session/prompt! s "retry")))
      (is (= "[Steering] keep this through a crash\n\nretry"
             (untag (get-in @(:requests h) [0 :messages 1 :content]))))
      (is (= [] (varv.inbox/pending (:dir h))))
      (finally (stop! h)))))

(deftest typed-cancellation-interrupts-a-busy-evaluation
  (let [h (harness "" [{:code "(Thread/sleep 60000)"} "done"])
        s (:s h)
        turn (future (session/prompt! s "start"))]
    (try
      (loop [n 0] (when (and (< n 200) (not (:evaluating @s))) (Thread/sleep 5) (recur (inc n))))
      (is (:evaluating @s))
      (session/receive-control! s {:id "control-test" :kind "cancel"})
      (is (= :cancelled (deref turn 10000 :timeout)))
      (is (not (:evaluating @s)))
      (finally (stop! h)))))


(deftest steering-is-acked-by-its-tag-not-by-matching-text
  (let [h (harness "" ["done"])
        s (:s h)]
    (try
      (varv.inbox/send! (:dir h) "[Steering] use the small build" nil {:kind :steer})
      (let [handed (session/take-mail! s)]
        (session/record! s {:role "tool" :content "earlier output said: use the small build"})
        (is (= 1 (count (varv.inbox/pending (:dir h)))) "the same words without the tag are not a delivery")
        (session/record! s {:role "tool" :content (str handed "\n\n=> :ok")})
        (is (= [] (varv.inbox/pending (:dir h)))))
      (finally (stop! h)))))

(deftest the-mailbox-wakes-the-session-and-a-cancel-never-starts-a-turn
  (let [h (harness "" ["done"])
        s (:s h)
        prompts (atom [])
        acked (atom [])
        deliver (session/mailbox-handler s {:prompt! (fn [text & _] (Thread/sleep (rand-int 20)) (swap! prompts conj text))
                                            :show! (fn [_]) :ack! #(swap! acked conj %)})]
    (try
      (doseq [i (range 5)] (deliver {:id (str "m" i) :text (str "message " i)}))
      (loop [n 0] (when (and (< n 300) (< (count @prompts) 5)) (Thread/sleep 10) (recur (inc n))))
      (is (= (repeat 5 session/mail-wake) @prompts) "each wakes the session, which takes the mail itself")
      (is (empty? @acked))
      (varv.inbox/send! (:dir h) "[Cancelled] stop now" nil {:kind :cancel :message-id "0000000007-o7"})
      (deliver {:id "0000000007-o7" :kind "cancel" :text "[Cancelled] stop now"})
      (deliver {:id "m9" :text "a reply that was already queued"})
      (loop [n 0] (when (and (< n 300) (< (count @acked) 1)) (Thread/sleep 10) (recur (inc n))))
      (is (= 5 (count @prompts)) "neither the cancel nor a later message starts a turn")
      (is (= "m9" (last @acked)))
      (is (= [] (filter #(= "cancel" (:kind %)) (varv.inbox/pending (:dir h)))) "its file is gone, which tells the sender")
      (is (= :cancelled (session/prompt! s "late mailbox prompt" :mailbox? true)))
      (is (empty? @(:requests h)) "no model request after the cancel")
      (finally (stop! h)))))

(deftest a-front-end-without-a-poller-still-acts-on-a-cancel
  (let [h (harness "" ["done"])
        stop-watch (session/watch-controls! (:s h) :scan-ms 10)]
    (try
      (varv.inbox/send! (:dir h) "[Cancelled] stop" nil {:kind :cancel :message-id "0000000008-o8"})
      (loop [n 0] (when (and (< n 300) (seq (varv.inbox/pending (:dir h)))) (Thread/sleep 10) (recur (inc n))))
      (is (= [] (varv.inbox/pending (:dir h))))
      (is (:cancelled @(:s h)))
      (finally (stop-watch) (stop! h)))))

(deftest a-cancel-wakes-the-watch-without-polling
  ;; T467: the sender's signal wakes the watch; its scan is only a fallback.
  (let [h (harness "" ["done"])
        _ (varv.inbox/announce! {:root (:dir h)} false)
        stop-watch (session/watch-controls! (:s h) :scan-ms 60000)]
    (try
      (Thread/sleep 100)
      (let [t0 (System/currentTimeMillis)]
        (varv.inbox/send! (:dir h) "[Cancelled] stop" nil {:kind :cancel :message-id "0000000010-o10"})
        (loop [n 0] (when (and (< n 300) (not (:cancelled @(:s h)))) (Thread/sleep 10) (recur (inc n))))
        (is (:cancelled @(:s h)))
        (is (< (- (System/currentTimeMillis) t0) 1000) "at once, not on the minute's scan"))
      (finally (stop-watch) (stop! h)))))

(deftest a-session-restarted-before-its-ack-reads-the-mail-once
  (let [h (harness "" ["done"])
        mail! #(varv.inbox/send! (:dir h) "[Reply] Keep the alias?: No" nil {:message-id "0000000007-o7"})]
    (try
      (mail!)
      (is (= :end-turn (session/prompt! (:s h) session/mail-wake)))
      (is (= 1 (count @(:requests h))))
      (mail!)
      (finally (stop! h)))
    (let [h2 (harness "" ["again"] (:dir h))]
      (try
        (is (= 1 (count (varv.inbox/pending (:dir h)))) "the file is back")
        (is (= :end-turn (session/prompt! (:s h2) session/mail-wake)))
        (is (empty? @(:requests h2)) "no second turn for mail the transcript holds")
        (is (= [] (varv.inbox/pending (:dir h))) "and the file is gone")
        (is (= 1 (count (filter #(str/includes? (str (:content %)) "[Mail 0000000007-o7]") (:messages @(:s h2))))))
        (varv.inbox/send! (:dir h) "a new one" nil {:message-id "0000000009-o9"})
        (is (= :end-turn (session/prompt! (:s h2) session/mail-wake)))
        (is (= 1 (count @(:requests h2))) "new mail is still read")
        (finally (stop! h2))))))

(deftest a-tool-result-carries-the-resources-line-every-quarter-hour
  (let [h (harness "" [{:code "1"} "ok" {:code "2"} "ok" {:code "3"} "ok"])
        s (:s h)]
    (session/prompt! s "first")
    (swap! s assoc :resources-at (- (System/currentTimeMillis) session/resources-every-ms 1000)
           :born-ms (- (System/currentTimeMillis) (* 75 60000)) :last-input 120000 :context-size nil :chain-teq 2200000.0
           :limits {:five_hour {:utilization 0.43 :resetsAt (quot (+ (System/currentTimeMillis) (* 125 60000)) 1000)}})
    (session/prompt! s "second")
    (session/prompt! s "third")
    (stop! h)
    (let [[a b c] (tool-results h)]
      (is (= "=> 1" a) "a fresh session waits a quarter hour before the first line")
      (is (re-find #"(?s)=> 2\n\n\[varv\] Resources: 1h15m since this session started; context 120k of \d+k tokens before a continuation session; thread spent 2\.2M teq \(10% of a 5h window\); 5h window 43% used, resets in 2h0\dm\. Keep context lean" b) b)
      (is (= "=> 3" c) "then not again until the next quarter hour"))))

(deftest the-resources-line-leaves-out-what-is-unknown
  (is (= "[varv] Resources: 5m since this session started. Keep context lean; a usage limit pauses you and resumes you after its reset."
         (session/resources-line {:born-ms 0 :manifest {:rollover-at-tokens 200000}} 300000)))
  (is (re-find #"context 100k of 160k tokens" (session/resources-line {:born-ms 0 :last-input 100000 :context-size 200000 :manifest {:rollover-at-tokens 200000}} 0))
      "a small model window lowers the threshold, as rollover-due? does")
  (is (re-find #"Over half a 5h window" (session/resources-line {:born-ms 0 :chain-teq 12000000.0 :manifest {:rollover-at-tokens 200000}} 0))
      "warns once thread spend crosses half a 5h window"))

(deftest cold-wake-rolls-over-instead-of-rewriting-a-cold-cache
  (let [h (harness "(ns varv.env) (def manifest {:rollover-at-tokens 200000 :cold-wake-minutes 55 :cold-wake-tokens 60000})"
                   [{:say "first" :usage {:input 80000 :cached 0 :written 80000 :output 100}}
                    "second"])
        s (:s h)
        first-dir (:dir @s)]
    (try
      (session/prompt! s "hello")
      (is (not (session/cold-wake? s)) "fresh cache does not trigger cold-wake")
      ;; Simulate 60 minutes idle with 80k in context.
      (swap! s assoc :last-request-ms (- (System/currentTimeMillis) (* 60 60000)))
      (is (session/cold-wake? s) "idle past 55m with >=60k triggers cold-wake")
      (session/prompt! s "after idle")
      (is (not= first-dir (:dir @s)) "prompt! rolled over to a fresh continuation")
      (is (re-find #"prompt cache expired while idle" (get-in @(:requests h) [1 :messages 1 :content])))
      (finally (stop! h)))))
