(ns varv.eval-test
  (:require [varv.hermetic :as hermetic]
            [babashka.fs :as fs]
            [varv.compare :as compare]
            [varv.labels :as labels]
            [varv.models :as models]
            [varv.session :as session]
            [varv.stats :as stats]
            [varv.workflow :as wf]
            [varv.tool-use :as tool-use]
            [varv.traces :as traces]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]))

(use-fixtures :once hermetic/fixture)

(deftest a-temp-xdg-state-home-isolates-child-wf-runs
  (let [real-root (wf/state-root)
        wf-bin (str (fs/path hermetic/bin-dir "wf"))
        repo (str (fs/create-temp-dir {:prefix "wf-eval-iso"}))
        home (str (fs/create-temp-dir {:prefix "wf-eval-state"}))]
    (with-redefs [wf/state-root (constantly (str (fs/path home "varv" "workflows")))]
      (let [s (session/new-session {:dir (str (fs/create-temp-dir {:prefix "wf-eval-conv"}))
                                    :init nil :cwd repo :env {"XDG_STATE_HOME" home}
                                    :model (models/default-model) :make-engine models/engine})]
        (try
          (session/start-repl! s)
          (let [code (str "(:out (babashka.process/shell {:out :string} " (pr-str wf-bin) " \"start\" \"investigation\" \"--task\" \"t\" \"--cwd\" "
                          (pr-str repo) "))")
                result (session/run-code! s "a" code)
                id (second (re-find #"run (\S+?-investigation)" result))]
            (is (some? id) result)
            (is (fs/exists? (fs/path (wf/state-root) id)) "the child wrote to the root the parent reads")
            (is (not= real-root (wf/state-root)))
            (is (not (fs/exists? (fs/path real-root id))) "the run never reached the real root"))
          (finally (session/close! s)))))))

(deftest fingerprints-cover-root-level-and-nested-sci-sources
  (let [desktop (str (fs/create-temp-dir {:prefix "varv-fingerprint-test"}))
        root (str (fs/path desktop "build/varv"))
        pi-sci (str (fs/path desktop "pi-sci"))
        direct (str (fs/path pi-sci "src/extension.ts"))
        nested (str (fs/path pi-sci "src/nested/helper.ts"))
        empty-sha "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"]
    (doseq [path [direct nested]]
      (fs/create-dirs (fs/parent path))
      (spit path ""))
    (with-redefs [compare/desktop desktop compare/root root compare/pi-sci pi-sci]
      (is (= {direct empty-sha nested empty-sha} (compare/fingerprint))))))

(defn- call [id code]
  {:id id :type "function" :function {:name "clojure" :arguments (json/generate-string {:code code})}})

(defn- conversation!
  "A conversation whose first turn guesses sh's arity and ends on a tool call."
  []
  (let [dir (str (fs/create-temp-dir {:prefix "varv-trace-test"}))]
    (spit (str (fs/path dir "messages.jsonl"))
          (str/join (for [m [{:role "user" :content "<skill name=\"poteto-mode\" location=\"x\">\nskill body\n</skill>\n\nlist the files"}
                             {:role "assistant" :content "" :tool_calls [(call "c1" "(fs/glob \".\" \"**/*.js\")")
                                                                         (call "c2" "(sh \"ls\" \"-la\")")]}
                             {:role "tool" :tool_call_id "c1" :content "=> []"}
                             {:role "tool" :tool_call_id "c2" :content "err:\nclojure.lang.ArityException: Wrong number of args (2) passed to: sci.impl.fns/fun/arity-1--1 [at init.clj:1:1]\n=> nil"}
                             {:role "user" :content "and now?"}
                             {:role "assistant" :content "Done."}]]
                      (str (json/generate-string m) "\n"))))
    (str (fs/canonicalize dir))))

(deftest pi-codemode-profile-loads-the-builtin-extension-and-declares-the-tool
  (let [args (compare/pi-args (compare/profiles :pi-codemode) "deepseek/deepseek-v4.1-flash" nil)]
    (is (= ["--extension" "builtin:codemode"] (subvec args (.indexOf args "--extension") (+ 2 (.indexOf args "--extension")))))
    (is (= "read,bash,edit,write,codemode" (last args)))
    (is (= ["--provider" "openrouter" "--model" "deepseek/deepseek-v4.1-flash"]
           (subvec args (.indexOf args "--provider") (+ 4 (.indexOf args "--provider")))))
    (is (= ["--no-extensions"] (filter #{"--no-extensions"} args))))
  (let [args (compare/pi-args (compare/profiles :pi) "m" {:script true})]
    (is (= ["--provider" "varv-eval" "--model" "script"]
           (subvec args (.indexOf args "--provider") (+ 4 (.indexOf args "--provider")))))
    (is (str/ends-with? (second (drop-while #(not= "--extension" %) args)) "eval/fixture-provider.ts"))))

(deftest assertions-locate-failures-in-a-real-transcript-shape
  (let [dir (conversation!)
        [trace] (traces/find-traces [dir])]
    (is (= {:guessed-arity ["step 2"] :no-final-answer ["turn 1"] :root-blind-glob ["step 1"]}
           (traces/check trace)))
    (is (= :real (:source trace)))))

(deftest errors-without-a-java-class-prefix-still-count-as-failed-steps
  (let [dir (str (fs/create-temp-dir {:prefix "varv-eval-sci-errors"}))]
    (spit (str (fs/path dir "messages.jsonl"))
          (str/join (for [m [{:role "user" :content "edit it"}
                             {:role "assistant" :content "" :tool_calls [(call "e1" "(edit! \"a.clj\" \"x\" \"y\")")]}
                             {:role "tool" :tool_call_id "e1" :content "err:\nclojure.lang.ExceptionInfo: Expected one match in a.clj, found 0 [at init.clj:1:1]\n=> nil"}
                             {:role "assistant" :content "" :tool_calls [(call "e2" "(pwd)")]}
                             {:role "tool" :tool_call_id "e2" :content "err:\nUnable to resolve symbol: pwd [at NO_SOURCE_PATH:1:1]\n=> nil"}
                             {:role "assistant" :content "Fixed."}]]
                      (str (json/generate-string m) "\n"))))
    (let [[trace] (traces/find-traces [dir])]
      (is (= ["clojure.lang.ExceptionInfo" "sci.UnresolvedSymbol"] (mapv :error (:steps trace))))
      (is (= {:unresolved-symbol ["step 2"]} (traces/check trace))))))

(deftest new-lint-assertions-and-interrupted-turns
  (let [dir (str (fs/create-temp-dir {:prefix "varv-eval-new-assertions"}))]
    (spit (str (fs/path dir "messages.jsonl"))
          (str/join (for [m [{:role "user" :content "go"}
                             {:role "assistant" :content ""
                              :tool_calls [(call "s1" "($ \"jj st # confirm\")")
                                           (call "s2" "(shot \"http://x\")")
                                           (call "s3" "(subs \"hi\" 0 10)")
                                           (call "s4" "(super-threads)")]}
                             {:role "tool" :tool_call_id "s1" :content "=> nil"}
                             {:role "tool" :tool_call_id "s2" :content "err:\nclojure.lang.ExceptionInfo: screenshot of http://x failed, exit 75: held"}
                             {:role "tool" :tool_call_id "s3" :content "err:\njava.lang.StringIndexOutOfBoundsException: Range [0, 10)"}
                             {:role "tool" :tool_call_id "s4" :content "[varv] Full output (99999 chars) saved to x. Your sandbox cannot read files; filter or select keys in Clojure instead."}
                             {:role "assistant" :content "Done."}
                             {:role "user" :content "interrupt me"}
                             {:role "assistant" :content "" :tool_calls [(call "s5" "(sh \"sleep 60\")")]}
                             {:role "tool" :tool_call_id "s5" :content "Skipped because the user interrupted."}]]
                      (str (json/generate-string m) "\n"))))
    (let [[trace] (traces/find-traces [dir])
          hits (traces/check trace)]
      (is (= {:confirm-cargo-cult ["step 1"]
              :shot-lock-timeout ["step 2"]
              :subs-oob ["step 3"]
              :sandbox-spill ["step 4"]}
             hits)
          "catches new failure classes and does not flag an interrupted turn as no-final-answer"))))

(defn- calls-conversation!
  "A one-turn conversation that makes CALLS, each answered with nil."
  [calls]
  (let [dir (str (fs/create-temp-dir {:prefix "varv-tool-use-test"}))]
    (spit (str (fs/path dir "messages.jsonl"))
          (str/join (for [m (concat [{:role "user" :content "go"} {:role "assistant" :content "" :tool_calls calls}]
                                    (for [c calls] {:role "tool" :tool_call_id (:id c) :content "=> nil"})
                                    [{:role "assistant" :content "Done."}])]
                      (str (json/generate-string m) "\n"))))
    (str (fs/canonicalize dir))))

(deftest tool-use-counts-file-work-in-sh-against-helpers
  (let [dir (calls-conversation! [(call "a" "($ \"cd src && grep -n foo *.clj | head\") (sh \"jj\" \"log\")")
                                  (call "b" "(read-lines \"x.clj\") (println \"(sh \\\"cat y\\\")\")")
                                  (call "c" "(sh (str \"sed -i s/a/b/ \" f)) (job \"ls -la\") (edit! \"x\" \"a\" \"b\") (write! \"y\" \"z\") (grep \"foo\")")
                                  (call "d" "(sh \"bash -c 'wc -l a'\") (ls \"src\") (sh \"timeout 5 rg x\")")])
        s (tool-use/summarize (traces/load-trace dir))]
    (is (= {:calls 4 :shell-commands 5 :bash-c 1
            :shell {:search 2 :edit 1}
            :helpers {:read 1 :edit 2 :search 1 :list 1}
            :primary {"grep" 1 "jj" 1 "sed" 1 "bash" 1 "rg" 1}}
           (dissoc s :dir :cohort))
        "a command inside a printed string is not run; job is not shell; cd, | head and timeout are skipped")
    (is (= {:without-search [1 5] :with-search [3 8]} (tool-use/shares s)))
    (is (str/includes? (tool-use/report [s]) "| all | 1 | 4 | 5 | 1 | 0/1 | 2/1 | 0/1 | 0/0 | 1/2 | 20% (1/5) | 38% (3/8) |"))))

(deftest rendering-elides-skills-and-flags-steps
  (let [text (traces/render (traces/load-trace (conversation!)))]
    (is (str/includes? text "> [skill poteto-mode expanded here]"))
    (is (not (str/includes? text "skill body")))
    (is (str/includes? text "### Step 2  FAILED clojure.lang.ArityException  [guessed-arity]"))
    (is (str/includes? text "## Turn 1  [no-final-answer]"))))

(deftest review-records-a-human-label-with-critique
  (let [dir (conversation!)
        data (str (fs/create-temp-dir {:prefix "varv-labels-test"}))]
    (with-redefs [labels/data-dir (constantly data)]
      (with-out-str (with-in-str "b\nended on a tool call\n" (labels/review! dir)))
      (is (= {:trace dir :labeler "human" :outcome "bad" :critique "ended on a tool call"}
             (select-keys (get (labels/load-labels) [dir "human"]) [:trace :labeler :outcome :critique]))))))

(deftest judge-sees-no-grader-verdict-and-returns-its-critique
  (let [prompt (atom nil)
        trace (assoc (traces/load-trace (conversation!)) :task "rename-function" :passed true :source :eval)
        verdict (labels/judge-trace (fn [text] (reset! prompt text)
                                      "Here you go.\n{\"critique\": \"Step 2 failed.\", \"outcome\": \"bad\"}")
                                    trace)]
    (is (= {:critique "Step 2 failed." :outcome "bad"} verdict))
    (is (str/includes? @prompt "### Step 2"))
    (is (not (str/includes? @prompt "grader")))
    (is (thrown? Exception (labels/parse-verdict "{\"outcome\": \"maybe\"}")))))

(deftest agreement-treats-bad-as-the-positive-class
  (let [label (fn [t who outcome] [[t who] {:trace t :labeler who :outcome outcome :critique (str who " on " t)}])
        result (get (labels/agreement (into {} [(label "t1" "human" "bad") (label "t1" "judge:a" "bad")
                                                (label "t2" "human" "bad") (label "t2" "judge:a" "good")
                                                (label "t3" "human" "good") (label "t3" "judge:a" "bad")
                                                (label "t4" "human" "good") (label "t4" "judge:a" "good")
                                                (label "t5" "judge:a" "bad")]))
                    "judge:a")]
    (is (= {:n 4 :tp 1 :fp 1 :fn 1 :tn 1 :precision 0.5 :recall 0.5 :true-negative-rate 0.5}
           (dissoc result :disagreements)))
    (is (= ["t2" "t3"] (sort (map :trace (:disagreements result)))))))

(deftest stats-count-timeouts-errors-and-live-runs
  (let [dir (conversation!)
        timeout-dir (str (fs/create-temp-dir {:prefix "varv-stats-test"}))
        state (str (fs/create-temp-dir {:prefix "varv-stats-state"}))]
    (spit (str (fs/path timeout-dir "messages.jsonl"))
          (str/join (for [m [{:role "user" :content "run the slow check"}
                             {:role "assistant" :content "" :tool_calls [(call "t1" "(sh \"make slow\")")]}
                             {:role "tool" :tool_call_id "t1" :content "Timed out after 120000 ms. The REPL process was killed and restarted, so live definitions are gone."}
                             {:role "assistant" :content "" :tool_calls [(call "t2" "(sh \"grep -n Timed src/varv/session.clj\")")]}
                             {:role "tool" :tool_call_id "t2" :content "161: (str \"Timed out after \" ms) The REPL process was killed and restarted"}
                             {:role "assistant" :content "It timed out."}]]
                      (str (json/generate-string m) "\n"))))
    (spit (str (fs/path timeout-dir "runs.jsonl"))
          (str/join (for [m [{:kind "turn" :ms 60000 :usage {:cost 1.5}}
                             {:kind "turn" :ms 30000 :usage {:cost 0.25}}
                             {:kind "llm" :parent "x" :ms 5000 :usage {:cost 9.0}}]]
                      (str (json/generate-string m) "\n"))))
    (with-redefs [wf/state-root (constantly state) wf/session-run-file (constantly nil)]
      (let [live (wf/start! :investigation {:cwd dir :task "t"})
            r (stats/report {:roots [dir timeout-dir] :state-root state})
            by-id (into {} (map (juxt :id identity) (:conversations r)))]
        (is (= {:cost 1.75 :wall-ms 90000} (select-keys (by-id (str (fs/file-name timeout-dir))) [:cost :wall-ms]))
            "cost and wall time sum the turn roots and skip their children")
        (is (nil? (:cost (stats/conversation-stats
                          {:dir (doto (str (fs/create-temp-dir {:prefix "varv-stats-nocost"}))
                                  (#(spit (str % "/runs.jsonl") "{\"kind\":\"turn\",\"ms\":5,\"usage\":{}}\n")))
                           :steps [] :turns []})))
            "turns that report no cost do not read as free")
        (is (= {:cost nil :wall-ms nil} (select-keys (by-id (str (fs/file-name dir))) [:cost :wall-ms]))
            "a conversation without runs.jsonl has no cost rather than zero")
        (is (= {:conversations 2 :prompts 3 :calls 4 :timeouts 1 :restarts 1 :errors 1 :cost 1.75 :wall-ms 90000} (:totals r))
            "a result quoting the timeout message is neither a timeout nor a restart")
        (is (= {:active 1} (:run-statuses r)))
        (is (= [live] (map :id (:runs r))))
        (is (= 1 (count (:conversations (stats/report {:roots [dir timeout-dir] :state-root state
                                                         :since (str (fs/file-name timeout-dir))
                                                         :until (str (fs/file-name timeout-dir))})))))))))
