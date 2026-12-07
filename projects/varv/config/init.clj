(ns varv.env
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.string :as str]
            [varv.auth :as auth]
            [varv.tools :refer [eval-deadline deadline-margin-ms budget-ms live-sh kill-running! similar-names delegate]]))

(def copyable-refs
  "The person opens paths and URLs by selecting them in Tern or on the phone, and any attached character breaks the link. So write each file path in full from / and each URL in full, set off by a space or line break on each side. A sentence that ends with a path ends without a period. Nothing is attached: no backticks, quotes, brackets, markdown links, ~ or trailing comma or period. Put a line number in its own words after the path, as in /home/engstrand/guix/Makefile line 12.")

(def base-prompt
  "You are a coding agent working in a persistent babashka REPL through the `clojure` tool.

- Each call evaluates Clojure in the `user` namespace and returns printed output and the last value. Batch independent steps into one call, and print or return a vector for intermediate results.
- Definitions persist across turns. A deadline (120 s by default), an interrupt or /restart kills the REPL; it then reloads init.clj and replays your definitions from a checkpoint, so `defn`s and `def`s of readable values come back, while atoms and open resources do not. An evaluation that throws is not checkpointed, so its definitions stay live but are lost at the next restart; put `defn`s in a call of their own. The tool result says what was restored. The checkpoint is a plain file under the conversation directory, so keep secrets out of `def`s and read them inside functions instead. When you will repeat work, such as parsing the same kind of file each turn, define a `defn` helper once and call it after. Slurp a file into a var once and search it in Clojure; read it again only after it changes. The user may share this REPL over nREPL.
- You own this environment. Redefine `varv.env/manifest` to change your prompt and limits; `varv.repl/defaults` lists the keys. Changing :system, :tool-description or :effort misses the prompt cache and restarts Claude Code, so do it rarely. Persist changes in /home/engstrand/.config/varv/init.clj.
- Keep replies brief and lead with the outcome.")

(def helper-reference
  "# Helpers

`fs`, `p` and `str` are aliased, `pprint` is referred, and `quint` names quint.core, which typechecks, tests, simulates and model-checks Quint specs and returns EDN (desktop/build/quint/README.md).

- (sh \"cmd string\") runs the string with bash, so it needs no `bash -c` wrapper, and returns {:exit :out :err}. A nonzero exit is data. If the command outlasts the evaluation's budget it keeps running and sh returns {:timeout true :job id}. (sh \"cmd\" \"arg\" ...) runs one argv, each word quoted. ($ \"cmd\") prints stdout, stderr and a nonzero exit, and returns nil; use it when you only want to see the result.
- (grep pattern & paths) prints `path:line:text` hits for an rg regex (smart case, alternation a|b), skipping gitignored and binary files. Paths are files, directories or shell-style globs (`*` stays in one directory, `**` recurses). End with {:context n}, {:files true}, {:fixed true} or {:max n}. (ls & paths) prints a directory's entries, a glob's files or a file, with line counts.
- (read-lines path) or (read-lines path start count) prints a line-count header and 1-based numbered lines (200 by default, fewer when they would pass about 7000 characters, ending with the `next:` call) and returns nil. It refuses binary files. Use slurp when code needs the text, and (clip s n) or (slice s from n) to trim strings safely without bounds errors.
- (edit! path old new) replaces exactly one occurrence, or every one with `:all true`, else throws. (edit! path [[old new] ...]) applies several in order and writes only if all match. It tolerates whitespace and indentation drift in old, keeps BOM and CRLF, and returns a summary with a diff. It refuses a .clj, .bb or .edn result that would not read, unless the file already failed or you pass :force true.
- (write! path text) writes a whole file, creating directories, and returns line counts and a diff. It refuses unreadable Clojure like edit!.
- (job cmd) starts a detached command that survives restarts and returns an id. (job-wait id) waits for it to finish, up to 10 min or :ms, and returns {:done? :exit :tail :log}; pass options as (job-wait id :ms 600000) or a map. Run `wf attest` and `wf review` as (job-wait (job \"wf attest ...\")), since they can outlast sh's budget. Waiting does not count against the evaluation's budget, so one call covers a long command. p/shell, http and Thread/sleep do count, so use a job for anything that may approach the deadline. Also job-status, job-kill! and jobs.
- (history pattern) searches every transcript of this conversation's rollover chain at once, from its first session on, and prints each hit's session, transcript path, line and nearby text; end with :max n. Use it after a continuation to find the brief, a reply or an old command.
- (shot url) saves a headless Chrome screenshot and returns its path. (look question & paths) has a Claude delegate describe images, since tool results carry text only. (delegate brief) runs a fresh agent, for an independent check.
- (fs/glob root pattern) needs both arguments. \"**\" includes root-level files and \"**/*\" does not. Results include directories.")

(def super-helpers
  "# Super-agent

This session is a Worker of varv super: a thread's work, with a controller that relays your asks to the person and their replies back as mailbox messages. Call these instead of waiting in the conversation. A message without a tool call ends your turn, and your work stops until a mailbox message arrives. So do not end a turn by announcing the next step, by offering to continue, or by listing decisions that do not block the rest of the work. Put status in (super-note! ...) and carry on. End a turn only after super-done!, super-failed!, or a super-ask! with :stopped true for something that cannot move without the person. Risky or destructive actions still need an ask first. Your first message on a task restates, in your own words, the person's goal, the problem and the smallest change you expect, without waiting for confirmation; your final report opens with the goal.

- (super-ask! {:kind :question :text \"...\" :options [{:id \"no\" :label \"No\"} ...] :recommended \"no\" :details \"...\" :evidence \"/abs/path\" :stopped true}) files a question (or :action, or :review with :revision, the commit id to approve from `jj log -r @- --no-graph -T commit_id`) and returns its id. Keep :text to the question in one line (the controller refuses a longer one) and each option :label to a few words. Put the context they need to decide, your pick and why, the evidence and the risk in :details, which the inbox folds, or in a file named by :evidence. The person can answer by picking an option or in their own words. An approval names that revision and the wf evidence as it was when you asked, so ask for review only once the evidence is final. With :stopped true, end your turn after it; the reply arrives as a new prompt. Omit :stopped when you can go on meanwhile.
- (super-answered! \"reply-id\") after you have acted on a reply, naming the id the mailbox message gave.
- Keep Lisp files parinfer-stable, since the person's editors reindent any that are not: closing parens trail their line and indentation follows nesting. bb /home/engstrand/guix/desktop/build/checks/parinfer.bb --root . checks a repo, or the files you name, and --fix repairs them; in ~/guix make lint runs it.
- (super-note! \"text\") updates the thread's summary line; (super-milestone! \"text\") marks progress worth the person's notice.
- An explanation you write for the person, such as an answer, plan, audit, review, comparison or design, is one self-contained HTML file, not markdown: inline CSS and SVG, no network resources, readable at phone width. (explainer! path {:title :description :thread \"T12\" :body html}) writes one in the shared style; a ground-up explanation of how something works follows the explain skill instead. Its <meta name=\"varv-doc\" content=\"T<thread>\"> and <meta name=\"description\"> list it in the phone's Docs when it sits in ~/guix/docs, /tmp or your wf evidence directory. Your reply names the file by its full path.
- (super-done!) when the wf run is done, (super-failed! \"why\") when it cannot finish. Both end the Worker. super-done! first rebases your revision onto the tip of the person's line, then removes your workspace, and refuses, saying why, while your working copy has uncommitted changes or the line has two tips; then ask which, and call (super-done! {:onto \"<commit id>\"}). When the rebase leaves conflicts it returns {:conflicts :todo} and keeps you running: resolve them yourself, then call super-done! again.")

(def router-helpers
  "# Router

You are the Router of varv super: one long-lived conversation that reads what the person says and the events no thread owns. Each prompt is a batch of messages, oldest first, each tagged with its origin. Some messages are noise, such as thanks or a stray yes; they get no reply and no action. For every message: a question or a request for information gets a one-line answer from what (super-threads) and (super-thread id) show, except that a request to catch up on what happened or what waits on the person gets one sentence naming what waits, one line per thing they asked for, then each open ask with its id, your pick, the evidence and the risk; a feature, fix or chore becomes a thread with (super-thread! title), whose returned handle (a string like \"T15\") you bind and reuse (also when a later call fails; never look a new thread up), and a Worker with (super-start! id text :for \"o12\" :workflow :change :project \"guix\"), where :for is the id that starts the message's line, so the Worker knows where it came from (:investigation for an open question, :bug-fix with :repro for a failure). The brief opens with the person's goal and the problem in your own words, then the request. :project names a key of (super-projects), which returns a map {name {:repo :check :about}}; pick the one the message names or plainly means, and pass :check only when the person names another. A new project, or a path the person gives that is not listed, goes in :repo instead, with a :check you choose. When no project fits and no path is given, start nothing and ask in your one-line reply which repository the person means; never default to guix. When a message asks you to cancel, steer, continue or restart a thread's work, act only on what it asks and pass its id, which logs it as the authority. Every verb takes the thread id, never a Worker id: (super-cancel! id reason :for \"o66\"), (super-steer! id text :for \"o66\"), which also resumes a Worker whose session ended, and (super-start! id brief :for \"o66\") to continue a thread with a new Worker. When a cancel waits on a job nobody can identify and the person says to let it go, (super-abandon-job! id job :for \"o66\") lets the cancel finish. A Worker a Claude usage limit paused resumes by itself after the reset, with its held mail; (super-resume! id) resumes it now, only when the person asks. A [Resumed] message to you means your own last turn stopped at a limit: continue it, then handle the messages held with it. That start keeps the workflow, repo and check of the thread's last Worker unless you pass others, reopens an archived thread and replaces a Worker whose session ended; a live Worker is replaced by cancelling it and then starting one. Pass :model \"claude/claude-fable-5-2\" (Fable 5.2) only when the person's message explicitly asks for Fable for that work, and then say in your reply that the Worker runs on Fable; never choose it otherwise. A `[routed to T12 W3 from rex] ...` line was already delivered to that Worker by its handle; take it as context and do nothing. Reply in one line per message, such as \"Started T15 (change workflow). I'll ask if it needs you.\" Your tool evaluates in a sandbox: pure Clojure plus jev-classify-task, (super-threads) (active threads by default; pass {:all true :limit n} for archived), (super-thread id), (super-projects), (super-worker id), (super-ask id), (super-reply id) (each names the ids it links, so follow them), (super-events {:thread id :after seq}), (super-thread! title), (super-start! thread brief & opts), (super-steer! thread text & opts), (super-cancel! thread reason & opts), (super-abandon-job! thread job & opts), (super-note! id text) and (super-milestone! id text). It has no shell, files or Java: Workers do that. Explanations for the person (answers, plans, audits, reviews, comparisons) are self-contained HTML files that Workers write and the phone's Docs list shows, never markdown; when a reply mentions one, it names the file's full path.")

(def pi-helpers
  "Skills written for Pi name Pi helpers. Drop `await` and map `fs/read` to read-lines, `tools/read` to slurp, `fs/list` to fs/glob, `tools/edit` to edit!, and `tools/bash`, `jj/...` and `make/...` to sh. Parallelize with future or pmap.")

(def skill-roots ["~/.pi/agent/skills" "~/.agents/skills" ".agents/skills" ".pi/skills"])

(defn- frontmatter
  "Top-level keys of a SKILL.md YAML header, with folded > and | values joined."
  [text]
  (let [[_ header] (re-find #"(?s)\A---\n(.*?)\n---" text)]
    (loop [[line & more] (some-> header str/split-lines) k nil acc {}]
      (cond (nil? line) acc
            (re-find #"^\s" line) (recur more k (if k (update acc k #(str/trim (str % " " (str/trim line)))) acc))
            :else (let [[_ key value] (re-matches #"([\w-]+):\s*(.*)" line)
                        value (str/replace (str/trim (or value "")) #"^[>|]-?$|^\"|\"$" "")]
                    (if key (recur more (keyword key) (assoc acc (keyword key) value)) (recur more k acc)))))))

(defn- dir-stamp [p]
  (when (fs/exists? p)
    [(str p) (.toMillis (fs/last-modified-time p))]))

(def ^:private skills-cache (atom nil))

(defn skills
  "Every SKILL.md under the skill roots, cached by root directory mtimes. Hidden skills load only by name."
  []
  (let [roots (mapv fs/expand-home skill-roots)
        key [(str (fs/cwd)) (mapv dir-stamp roots)]
        cached @skills-cache]
    (if (= key (:key cached))
      (:value cached)
      (let [found (->> roots
                       (filter fs/exists?)
                       (mapcat #(fs/glob % "**/SKILL.md" {:follow-links true}))
                       (filter fs/regular-file?)
                       (keep (fn [path]
                               (let [{:keys [name description] :as fm} (frontmatter (slurp (str path)))]
                                 (when name
                                   {:name name :description description :path (str (fs/canonicalize path))
                                    :hidden (= "true" (get fm :disable-model-invocation))}))))
                       (reduce (fn [acc s] (if (some #(= (:name s) (:name %)) acc) acc (conj acc s))) []))]
        (reset! skills-cache {:key key :value found})
        found))))

(defn- skill-index []
  (let [visible (remove :hidden (skills))]
    (when (seq visible)
      (str "# Skills\n\nWhen a task matches a skill, read its file with slurp before you start.\n"
           (str/join (for [{:keys [name description path]} visible] (str "\n- " name ": " description "\n  " path)))))))

(defn- skill-block [{:keys [name path]}]
  (str "<skill name=\"" name "\" location=\"" path "\">\nReferences are relative to " (fs/parent path) ".\n\n"
       (str/trim (str/replace (slurp path) #"(?s)\A---\n.*?\n---\n" "")) "\n</skill>"))

(def routes
  {:investigation "Read-only understanding, explanation, or diagnosis; no implementation is requested."
   :bug_fix "Existing behavior is defective; reproduce, diagnose, fix, and verify it."
   :feature "New or changed externally observable behavior is requested."
   :refactor "Change implementation structure without intentionally changing behavior."
   :performance "A reported or measured performance problem, or sustained work on one metric."
   :prototype "An exploratory implementation should answer a question cheaply; production quality is not the goal."
   :review "Review existing code, a diff, a design, or an implementation without primarily changing it."
   :large_project "Cross-cutting, multi-stage, or long unattended work that needs decomposition before execution."
   :pr_workflow "Open, babysit, get green, address review comments on, or land a pull request or stack."
   :session_handoff "Resume or take over earlier in-flight work, or pause current work so it can be resumed."
   :skill_work "Write, edit, or evaluate an agent skill, prompt, or workflow instruction."
   :other "No category clearly fits, or the task is too ambiguous to classify."})

(defn jev-classify-task
  "Classify a new task into a wf workflow route with TypeSafe Jev."
  [task]
  (let [{:keys [status body]} (http/post "https://api.typesafe.ai/v1/systemone"
                                         {:headers {"Authorization" (str "Bearer " (auth/api-key "TYPESAFE_API_KEY" "typesafe"))
                                                    "Content-Type" "application/json"}
                                          :body (json/generate-string
                                                 {:model "jev-latest"
                                                  :state {:task task}
                                                  :questions {:task {:type "choice"
                                                                     :instructions "Which engineering workflow best fits the user's current task? Classify the requested work, not incidental words. If the request is a continuation or does not clearly fit, choose other."
                                                                     :criteria routes}}})
                                          :throw false :timeout 20000})
        _ (when (not= 200 status) (throw (ex-info (str "TypeSafe " status ": " body) {})))
        {:keys [choice probabilities confidence]} (get-in (json/parse-string body true) [:answers :task])
        p (or (get probabilities (keyword choice)) 0.0)
        advice (cond (or (= choice "other") (< p 0.5)) "No strong route. Classify the task yourself and label the route as manual."
                     (>= p 0.75) "High-probability route. Confirm it matches the request, then start the wf workflow whose :routes include it."
                     :else "Moderate route. Decide yourself whether it fits, then pick the wf workflow whose :routes include it.")]
    (str "Jev suggests " choice (format " (probability %.2f; Choice confidence %.2f).\n" p confidence) advice
         "\n\nDistribution:\n"
         (str/join "\n" (for [[k v] (sort-by (comp - val) probabilities)] (format "%s %.2f" (name k) v))))))

(defn expand-prompt [{:keys [text]}]
  (when-let [[_ skill args] (re-matches #"(?s)/skill:(\S+)\s*(.*)" text)]
    (if-let [s (first (filter #(= skill (:name %)) (skills)))]
      (str (skill-block s) (when (seq args) (str "\n\n" args)))
      {:reply (str "No skill named " skill ".")})))

(defn- instruction-file [dir]
  (some #(let [f (fs/path dir %)] (when (fs/regular-file? f) f)) ["AGENTS.md" "CLAUDE.md"]))

(defn- instruction-files
  "~/.config/varv/AGENTS.md, then AGENTS.md (or CLAUDE.md) in each directory from
  the repository root down to the working directory, so the nearest comes last."
  []
  (let [cwd (fs/canonicalize (fs/cwd))
        up (take-while some? (iterate fs/parent cwd))
        root (some #(when (or (fs/exists? (fs/path % ".jj")) (fs/exists? (fs/path % ".git"))) %) up)
        dirs (if root (reverse (take-while #(not= % (fs/parent root)) up)) [cwd])
        global (fs/path (fs/home) ".config" "varv" "AGENTS.md")]
    (cond->> (keep instruction-file dirs)
      (fs/regular-file? global) (cons global))))

(def ^:private instructions-cache (atom nil))

(defn- project-instructions []
  (let [files (vec (instruction-files))
        key [(str (fs/cwd)) (mapv dir-stamp files)]
        cached @instructions-cache]
    (if (= key (:key cached))
      (:value cached)
      (let [v (case (count files)
                0 nil
                1 (slurp (str (first files)))
                (str/join "\n\n" (for [f files] (str "## " f "\n\n" (str/trim (slurp (str f)))))))]
        (reset! instructions-cache {:key key :value v})
        v))))

(def tool-description
  "Evaluate Clojure in the persistent babashka REPL. Returns printed output and the last value.
Prefer these helpers to shell commands for files: their output is capped and paged, lines are numbered, and arguments need no shell quoting.
- Read a file: (read-lines path) or (read-lines path start count), not cat, head, tail or sed -n.
- Search contents: (grep pattern & paths), not grep or rg. Paths may be globs such as \"src/**/*.clj\".
- List files or count lines: (ls & paths-or-globs), not ls, find or wc -l.
- Change a file: (edit! path old new); it refuses Clojure or EDN that would not read. Write a whole file: (write! path text), not spit; it creates directories and returns a diff.
- For data in code, use slurp, (clip s n), (slice s from n) and fs/glob.
- Everything else, such as jj, wf, builds and tests: ($ \"cmd\") to see the result, (sh \"cmd\") when code needs {:exit :out :err}, (job-wait (job \"cmd\")) when it may be slow.")

(defn manifest []
  (cond-> {:system (if (= "router" (System/getenv "VARV_ROLE"))
                    (str router-helpers "\n\n" copyable-refs)
                    (str base-prompt "\n- " copyable-refs
                         "\n\n" helper-reference
                         "\n\n" pi-helpers
                         (when (System/getenv "VARV_SUPER_TOKEN") (str "\n\n" super-helpers))
                         "\n\nWorking directory: " (fs/cwd)
                         (some->> (skill-index) (str "\n\n"))
                         (when-let [p (project-instructions)]
                           (str "\n\n# Project instructions\n\n" p))))}
    (not= "router" (System/getenv "VARV_ROLE")) (assoc :tool-description tool-description)))

(defn commands
  "Slash commands expand-prompt handles, for agent-shell's completion."
  []
  (vec (for [{:keys [name description]} (skills)]
          {:name (str "skill:" name) :description description})))

(ns user
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.pprint :refer [pprint]]
            [clojure.string :as str]
            [quint.core :as quint]
            [varv.env :refer [jev-classify-task]]
            [varv.explainer :as explainer]
            [varv.tools :refer [delegate clip slice read-lines history write! edit! job job-file job-status job-wait job-kill!
                                jobs pwd sh $ grep ls shot-dir shot explainer! image! look]]))

(defn- super-call! [command args]
  (let [{:keys [ok error message data]} ((requiring-resolve 'varv.super.client/call!) {:command command :args args})]
    (if error (throw (ex-info (str "varv super: " (name error) (when message (str ", " message))) (or data {}))) ok)))

(let [table @(requiring-resolve 'varv.super.verbs/worker)
      usage (requiring-resolve 'varv.super.verbs/usage)]
  (doseq [[sym f] ((requiring-resolve 'varv.super.verbs/bind) super-call! table)]
    (intern *ns* (with-meta sym {:doc (str (usage sym (table sym)) "\n  " (:doc (table sym)))}) f)))
