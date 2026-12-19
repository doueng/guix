#!/usr/bin/env snabb
;; Contract, parse/boundary, regression, and temp-dir integration checks for
;; desktop/configs/antigravity/agents/manager.md, agy-threads, and agy-super.
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[agy-threads :as at])

(def failures (atom 0))
(defn check [what ok]
  (println (if ok "ok  " "FAIL") what)
  (when-not ok (swap! failures inc)))

(defn- write-jsonl! [path maps]
  (fs/create-dirs (fs/parent path))
  (spit path (str (str/join "\n" (map json/generate-string maps)) "\n")))

;; 1. Static config contract for manager.md
(let [agent-file (str root "/desktop/configs/antigravity/agents/manager.md")
      body (when (fs/exists? agent-file) (slurp agent-file))]
  (check "manager.md exists" (some? body))
  (when body
    (check "manager.md has valid YAML frontmatter delimiter" (str/starts-with? body "---\n"))
    (check "manager.md declares name: manager" (boolean (re-find #"(?m)^name:\s*manager\s*$" body)))
    (check "manager.md declares mainAgent: true and subagent: false"
           (and (boolean (re-find #"(?m)^mainAgent:\s*true\s*$" body))
                (boolean (re-find #"(?m)^subagent:\s*false\s*$" body))))
    (check "manager.md omits explicit tools list (inherits full default toolset)"
           (not (boolean (re-find #"(?m)^tools:" body))))
    (check "manager.md directs isolated .jj-workspaces/agy-* for edits and inherit for read-only"
           (and (str/includes? body ".jj-workspaces/agy-")
                (str/includes? body "Workspace: \"inherit\"")))))

;; 2. Pure parse / boundary / regression checks
(check "parse-jsonl-lines skips blank and half-written trailing lines"
       (= [{:step_index 0} {:step_index 1}]
          (at/parse-jsonl-lines "{\"step_index\":0}\n\n{\"step_index\":1}\n{\"step_index\":2,\"trun")))

(check "unquote-arg decodes JSON-encoded strings, arrays, and passes raw strings"
       (and (= "Kaj Researcher" (at/unquote-arg "\"Kaj Researcher\""))
            (= ["id-1" "id-2"] (at/unquote-arg "[\"id-1\",\"id-2\"]"))
            (= "plain" (at/unquote-arg "plain"))
            (nil? (at/unquote-arg nil))))

(check "extract-user-request strips <USER_REQUEST> wrapper and metadata"
       (= "fix the bug"
          (at/extract-user-request "<USER_REQUEST>\nfix the bug\n</USER_REQUEST>\n<ADDITIONAL_METADATA>x</ADDITIONAL_METADATA>")))

(check "subagent-handle formats @type:Role-With-Hyphens"
       (= "@research:Kaj-Scrollback-Audit" (at/subagent-handle "research" "Kaj Scrollback Audit")))

;; Regression reproducer: stdout of run_command mentioning 'Created the following subagent:'
;; without an actual invoke_subagent tool call must not fabricate a subagent.
(let [steps [{:step_index 0 :type "PLANNER_RESPONSE" :status "DONE"
              :tool_calls [{:name "run_command" :args {:CommandLine "\"cat log\""}}]}
             {:step_index 1 :type "GENERIC" :status "DONE"
              :content "Created the following subagent:\n{\"conversationId\":\"11111111-1111-1111-1111-111111111111\"}"}
             {:step_index 2 :type "GENERIC" :status "DONE"
              :content "You have 1 active subagent(s):\n[{\"conversationId\":\"11111111-1111-1111-1111-111111111111\",\"role\":\"Fake\"}]"}]]
  (check "regression: run_command output does not create phantom subagents"
         (empty? (at/extract-subagents steps))))

;; Parallel FIFO invoke_subagent matching, jj workspace badge, and kill tracking
(let [cid1 "11111111-1111-1111-1111-111111111111"
      cid2 "22222222-2222-2222-2222-222222222222"
      steps [{:step_index 0 :type "PLANNER_RESPONSE" :status "DONE" :created_at "2026-12-19T18:00:00Z"
              :tool_calls [{:name "invoke_subagent"
                            :args {:Role "\"Kaj Audit\"" :TypeName "\"research\""
                                   :Prompt "\"Read-only survey\"" :Workspace "\"inherit\""}}
                           {:name "invoke_subagent"
                            :args {:Role "\"Auth Fix\"" :TypeName "\"self\""
                                   :Prompt "\"Edit inside /repo/.jj-workspaces/agy-auth-fix\""
                                   :Workspace "\"inherit\""}}]}
             {:step_index 1 :type "GENERIC" :status "DONE" :created_at "2026-12-19T18:00:01Z"
              :content (str "Created the following subagent:\n"
                            (json/generate-string {:conversationId cid1 :workspaceUris ["file:///repo"]}))}
             {:step_index 2 :type "GENERIC" :status "DONE" :created_at "2026-12-19T18:00:02Z"
              :content (str "Created the following subagent:\n"
                            (json/generate-string {:conversationId cid2 :workspaceUris ["file:///repo"]}))}
             {:step_index 3 :type "PLANNER_RESPONSE" :status "DONE" :created_at "2026-12-19T18:01:00Z"
              :tool_calls [{:name "manage_subagents"
                            :args {:Action "\"kill\"" :ConversationIds (json/generate-string [cid1])}}]}]
      subs (at/extract-subagents steps)]
  (check "parallel invoke_subagent matches both subagents in FIFO order" (= [cid1 cid2] (mapv :id subs)))
  (check "read-only subagent has nil jj-workspace and killed? tracked"
         (and (nil? (:jj-workspace (first subs))) (true? (:killed? (first subs)))))
  (check "editing subagent extracts jj-workspace badge and remains unkilled"
         (and (= "agy-auth-fix" (:jj-workspace (second subs)))
              (false? (:killed? (second subs)))
              (= "@self:Auth-Fix" (:handle (second subs))))))

;; State derivation boundaries
(check "derive-thread-state covers starting, running, idle, error, killed"
       (and (= :starting (:state (at/derive-thread-state [] {:killed? false})))
            (= :killed (:state (at/derive-thread-state [{:type "PLANNER_RESPONSE" :status "DONE"}] {:killed? true})))
            (= :error (:state (at/derive-thread-state [{:type "GENERIC" :status "ERROR" :content "boom"}] {:killed? false})))
            (= :idle (:state (at/derive-thread-state [{:type "PLANNER_RESPONSE" :status "DONE" :content "Done."}] {:killed? false})))
            (= :running (:state (at/derive-thread-state [{:type "PLANNER_RESPONSE" :status "DONE"
                                                          :tool_calls [{:name "run_command" :args {:toolSummary "\"Tests\""}}]}]
                                                        {:killed? false})))))

;; 3. Thin real-boundary integration using a temporary data-dir + real CLI binaries
(let [tmp (str (fs/create-temp-dir {:prefix "agy-threads-test-"}))
      parent-id "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
      child-id "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"]
  (try
    (fs/create-dirs (str tmp "/annotations"))
    (spit (str tmp "/annotations/" parent-id ".pbtxt") "title:\"Super Agent Session\"\n")
    (write-jsonl! (at/transcript-path tmp parent-id)
                  [{:step_index 0 :type "USER_INPUT" :status "DONE" :created_at "2026-12-19T18:00:00Z"
                    :content "<USER_REQUEST>\nFix parser and audit docs\n</USER_REQUEST>"}
                   {:step_index 1 :type "PLANNER_RESPONSE" :status "DONE" :created_at "2026-12-19T18:00:01Z"
                    :tool_calls [{:name "invoke_subagent"
                                  :args {:Role "\"Parser Fix\"" :TypeName "\"self\""
                                         :Prompt "\"Work in /repo/.jj-workspaces/agy-parser\""}}]}
                   {:step_index 2 :type "GENERIC" :status "DONE" :created_at "2026-12-19T18:00:02Z"
                    :content (str "Created the following subagent:\n"
                                  (json/generate-string {:conversationId child-id :workspaceUris ["file:///repo"]}))}
                   {:step_index 3 :type "PLANNER_RESPONSE" :status "DONE" :created_at "2026-12-19T18:00:03Z"
                    :content "Dispatched Parser Fix in agy-parser."}])
    (write-jsonl! (at/transcript-path tmp child-id)
                  [{:step_index 0 :type "SYSTEM_MESSAGE" :status "DONE" :created_at "2026-12-19T18:00:02Z"
                    :content "Work in /repo/.jj-workspaces/agy-parser"}
                   {:step_index 1 :type "PLANNER_RESPONSE" :status "DONE" :created_at "2026-12-19T18:00:05Z"
                    :thinking "Inspecting parser boundary cases."
                    :tool_calls [{:name "edit_file" :args {:Path "\"/repo/.jj-workspaces/agy-parser/p.clj\""}}]}])

    (let [once (p/sh {:continue true} (str root "/desktop/bin/agy-threads") "--once" "--data-dir" tmp)
          edn-out (p/sh {:continue true} (str root "/desktop/bin/agy-threads") "--edn" "--data-dir" tmp)
          parents-out (p/sh {:continue true} (str root "/desktop/bin/agy-threads") "--parents" "--data-dir" tmp)
          tree (when (zero? (:exit edn-out)) (edn/read-string (:out edn-out)))]
      (check "agy-threads --once exits 0 and prints parent + running child + jj badge"
             (and (zero? (:exit once))
                  (str/includes? (:out once) "Super Agent Session")
                  (str/includes? (:out once) "Parser Fix")
                  (str/includes? (:out once) "[agy-parser]")
                  (str/includes? (:out once) "running")))
      (check "agy-threads --edn returns structured parent + subagent tree"
             (and (zero? (:exit edn-out))
                  (= parent-id (get-in tree [:parent :id]))
                  (= 1 (count (:subagents tree)))
                  (= :running (get-in tree [:subagents 0 :state]))))
      (check "agy-threads --parents excludes child subagents from top-level list"
             (and (zero? (:exit parents-out))
                  (str/includes? (:out parents-out) "aaaaaaaa")
                  (not (str/includes? (:out parents-out) "bbbbbbbb"))))
      (let [tl (at/format-timeline (at/read-transcript (at/transcript-path tmp child-id)) {:width 60 :show-thinking? true})
            narrow (at/render-frame {:rows 20 :cols 60 :focus :list :selected-idx 1 :scroll-offset 0
                                     :follow? true :show-thinking? true :pinned? false :tree tree
                                     :timeline tl :now-ms 1797703210000 :kaj-pane "7"})
            wide (at/render-frame {:rows 28 :cols 130 :focus :log :selected-idx 1 :scroll-offset 0
                                   :follow? true :show-thinking? false :pinned? true :tree tree
                                   :timeline tl :now-ms 1797703210000 :kaj-pane nil})]
        (check "render-frame renders both stacked (narrow) and side-by-side (wide) layouts"
               (and (str/includes? narrow "Parser Fix")
                    (str/includes? narrow "edit_file")
                    (str/includes? wide "│")
                    (str/includes? wide "[pinned]")))))

    ;; agy-super dry-run planning inside and outside Kaj
    (let [in-kaj (p/sh {:continue true
                        :extra-env {"TERM_PROGRAM" "kaj" "KAJ_PANE" "9" "AGY_SUPER_DRY_RUN" "1"}}
                       (str root "/desktop/bin/agy-super") "--model" "pro")
          plan (when (zero? (:exit in-kaj)) (edn/read-string (:out in-kaj)))
          no-pane (p/sh {:continue true
                         :extra-env {"TERM_PROGRAM" "kaj" "KAJ_PANE" "9" "AGY_SUPER_DRY_RUN" "1"}}
                        (str root "/desktop/bin/agy-super") "--no-pane")]
      (check "agy-super inside Kaj plans companion agy-threads pane + agy --agent manager"
             (and (zero? (:exit in-kaj))
                  (= "9" (:kaj-pane plan))
                  (str/includes? (str (:pane-cmd plan)) "--kaj-pane 9")
                  (= ["agy" "--agent" "manager" "--model" "pro"] (:agy-argv plan))))
      (check "agy-super --no-pane skips companion pane"
             (and (zero? (:exit no-pane))
                  (nil? (:pane-cmd (edn/read-string (:out no-pane)))))))
    (finally
      (fs/delete-tree tmp))))

(System/exit (if (zero? @failures) 0 1))
