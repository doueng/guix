(ns varv.init-test
  "Loads the installed init.clj in a real session, the same path a conversation takes."
  (:require [varv.hermetic :as hermetic]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [varv.conversation :as conversation]
            [varv.models :as models]
            [varv.transcript :as transcript]
            [varv.repl :as repl]
            [varv.session :as session]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]))

(use-fixtures :once hermetic/fixture)

(deftest init-loads-in-a-real-session
  (let [init hermetic/init-file
        s (session/new-session {:dir (str (fs/create-temp-dir {:prefix "varv-init-test"}))
                                :init init
                                :cwd hermetic/varv-dir
                                :model (models/default-model)
                                :make-engine models/engine
                                :emit (fn [_])})]
    (try
      (is (nil? (session/start-repl! s)) "init.clj should load in the child REPL")
      (let [conn (:repl @s)]
        (is (= "false" (:value (repl/eval! conn "(boolean (resolve 'wf-attest))" 30000))) "runs go through the wf command, under sh's budget")
        (is (= "true" (:value (repl/eval! conn "(every? resolve '[shot look delegate memory-search])" 30000))))
        (is (= "true" (:value (repl/eval! conn "(let [t (:system (varv.env/manifest))] (every? #(str/includes? t %) [\"(shot url)\" \"(look question\" \"(delegate brief)\" \"(memory-search query\"]))" 30000))))
        (is (= "true" (:value (repl/eval! conn "(boolean (resolve 'jev-classify-task))" 30000))))
        (is (= "true" (:value (repl/eval! conn (str "(str/includes? (:system (varv.env/manifest)) " (pr-str (str (fs/path hermetic/varv-dir "skills" "property-tests" "SKILL.md"))) ")") 30000)))
            "varv's own skills are listed for every Worker, wherever it works")
        (is (= "true" (:value (repl/eval! conn "(let [d (:tool-description (varv.env/manifest))] (every? #(str/includes? d %) [\"(outline path)\" \"(read-lines path)\" \"(grep pattern\" \"(ls \" \"(edit! path\"]))" 30000)))
            "the tool description names the helper for each file operation")
        (is (= "\"0\\n\"" (:value (repl/eval! conn "(:out (sh \"timeout 5 cat; echo $?\"))" 30000)))
            "a command that reads stdin should see EOF, not hang")
        (is (= "\"0\\n\"" (:value (repl/eval! conn "(:out @(p/process {:in :inherit :out :string} \"bash\" \"-c\" \"timeout 5 cat; echo $?\"))" 30000)))
            "the REPL's own stdin should be at EOF for children that inherit it"))
      (finally (session/close! s)))))

(defn- session-with-deadline [ms]
  (let [s (session/new-session {:dir (str (fs/create-temp-dir {:prefix "varv-budget-test"}))
                                :init hermetic/init-file
                                :cwd hermetic/varv-dir
                                :model (models/default-model)
                                :make-engine models/engine
                                :emit (fn [_])})]
    (session/start-repl! s)
    (swap! s assoc :manifest (assoc repl/defaults :deadline-ms ms))
    s))

(deftest long-helpers-return-before-the-deadline-and-the-repl-survives
  (let [s (session-with-deadline 5000)
        run #(session/run-code! s (str (random-uuid)) %)]
    (try
      (repl/eval! (:repl @s) "(alter-var-root #'varv.env/deadline-margin-ms (constantly 2500))" 5000)
      (run "(def kept 1)")
      (let [start (System/currentTimeMillis)
            slow (run "(def r (sh \"echo early; sleep 6; echo late; exit 4\")) (select-keys r [:exit :timeout :out])")
            waited (run "(def j (job \"sleep 4\")) (:done? (job-wait j :ms 60000))")]
        (is (str/includes? slow ":timeout true") slow)
        (is (str/includes? slow ":exit nil") slow)
        (is (str/includes? slow "early") "sh returns the output so far")
        (is (str/ends-with? (str/trim waited) "=> true") "job-wait moved the deadline past the 3 s budget and finished the wait")
        (is (< (- (System/currentTimeMillis) start) 30000) "sh stopped at its budget and job-wait took only as long as the job"))
      (is (str/ends-with? (run "kept") "=> 1") "the REPL was not killed")
      (let [finished (run "((juxt :done? :exit :tail) (job-wait (:job r) :ms 5000))")]
        (is (str/includes? finished "[true 4 \"early\\nlate\"]") finished))
      (finally (session/close! s)))))

(deftest sh-keeps-exit-and-streams-separate
  (let [s (session-with-deadline 60000)]
    (try
      (is (str/includes? (session/run-code! s "a" "(sh \"echo o; echo e >&2; exit 3\")")
                         "{:out \"o\\n\", :err \"e\\n\", :exit 3}"))
      (let [start (System/currentTimeMillis)
            broken (session/run-code! s "c" "(sh \"echo 'oops\")")]
        (is (not (str/includes? broken ":timeout")) broken)
        (is (str/includes? broken ":exit 2") broken)
        (is (str/includes? broken "unexpected EOF") "bash's error reaches :err")
        (is (< (- (System/currentTimeMillis) start) 15000) "a syntax error returns well before the 60s deadline"))
      (is (str/includes? (session/run-code! s "d" "(sh \"echo hi # note\")") "{:out \"hi\\n\""))
      (is (str/ends-with? (session/run-code! s "b" "(count (jobs))") "=> 0") "a finished sh leaves no job")
      (finally (session/close! s)))))

(deftest an-interrupt-stops-a-running-sh
  (let [s (session-with-deadline 60000)
        tmp (fs/create-temp-dir {:prefix "varv-sh-kill"})
        started-file (str (fs/path tmp "started"))
        marker (str (fs/path tmp "ran"))
        call (future (session/run-code! s "a" (str "(sh \"touch " started-file "; sleep 2; touch " marker "\")")))]
    (try
      (is (hermetic/wait-for #(fs/exists? started-file)) "sh started")
      (session/interrupt! s)
      (deref call 10000 nil)
      (Thread/sleep 2200) ; test-hygiene: ok, waits past sleep 2 to verify killed child never touches marker
      (is (not (fs/exists? marker)) "the detached command died with the interrupt")
      (is (empty? (fs/glob (:repl-dir @s) "jobs/*")) "an interrupted sh leaves no job files")
      (finally
        (session/close! s)
        (fs/delete-tree tmp)))))

(deftest history-searches-the-whole-rollover-chain
  (let [s (session-with-deadline 60000)
        dir (:repl-dir @s)
        run #(session/run-code! s (str (random-uuid)) %)]
    (try
      (transcript/append! dir {:role "user" :content "[T1 brief for W1] fix the flaky build"})
      (let [next-dir (conversation/continue! dir (str "varv-history-test-" (random-uuid)))]
        (transcript/append! next-dir {:role "assistant" :content (str (apply str (repeat 500 "x")) " still flaky")})
        (let [out (run "(history \"flaky\")")]
          (is (str/includes? out (str "session 1 of 2: " dir "/messages.jsonl\n  line 1 user: [T1 brief for W1] fix the flaky build")) out)
          (is (str/includes? out (str "session 2 of 2: " next-dir "/messages.jsonl")) out)
          (is (str/includes? out "x still flaky") "the snippet shows the text around a late match")
          (is (< (count out) 1000) "a long message is clipped"))
        (is (str/includes? (run "(history \"flaky\" :max 1)") "1 more; pass :max"))
        (is (str/includes? (run "(history \"nowhere\")") "No message in this chain matches"))
        (fs/delete-tree next-dir))
      (finally (session/close! s)))))

(deftest jobs-survive-a-repl-restart
  (let [init hermetic/init-file
        s (session/new-session {:dir (str (fs/create-temp-dir {:prefix "varv-job-test"}))
                                :init init
                                :cwd hermetic/varv-dir
                                :model (models/default-model)
                                :make-engine models/engine
                                :emit (fn [_])})]
    (try
      (is (nil? (session/start-repl! s)))
      (let [id (:value (repl/eval! (:repl @s) "(job \"sleep 1; echo done; exit 7\")" 30000))]
        (is (string? id))
        (is (= "true" (:value (repl/eval! (:repl @s) (str "(loop [n 100] (let [f (job-file " id " \".start\")] (cond (fs/exists? f) (boolean (re-matches #\"[0-9]+\" (str/trim (slurp f)))) (pos? n) (do (Thread/sleep 10) (recur (dec n))) :else false)))") 30000))))
        (is (= "false" (:value (repl/eval! (:repl @s) (str "(:done? (job-status " id "))") 30000)))
            "job should return while the command still runs")
        (is (nil? (session/restart-repl! s)))
        (is (= "[true 7 \"done\"]"
               (:value (repl/eval! (:repl @s) (str "((juxt :done? :exit :tail) (job-wait " id " :ms 20000))") 30000))))
        (is (= "1" (:value (repl/eval! (:repl @s) "(count (jobs))" 30000))))
        (is (= "true" (:value (repl/eval! (:repl @s) (str "(= (str/trim (slurp (job-file " id " \".boot\"))) (str/trim (slurp \"/proc/sys/kernel/random/boot_id\")))") 30000)))
            "a job records the boot it started in")
        (is (= "[true false true]"
               (:value (repl/eval! (:repl @s) (str "(do (spit (job-file \"lost\" \".cmd\") \"sleep 9\") (spit (job-file \"lost\" \".boot\") \"an-earlier-boot\")"
                                                   " (let [t (System/currentTimeMillis) st (job-wait \"lost\" :ms 20000)] [(:lost? st) (:done? st) (< (- (System/currentTimeMillis) t) 5000)]))") 30000)))
            "job-wait does not wait on a job the machine rebooted under"))
      (is (= "true" (:value (repl/eval! (:repl @s) "(let [t (:system (varv.env/manifest))] (boolean (and (str/includes? t \"job-wait\") (str/includes? t \"120 s\"))))" 30000)))
          "the prompt should name the deadline and the job helpers")
      (finally (session/close! s)))))

(def ^:private fake-flatpak
  "A flatpak that acts like Chrome's sandbox: it leaves SIGTERM-ignoring processes that name the profile, one in
  its tree and one that left it, and writes the screenshot unless the URL says hang. Like the sandbox, it can read a
  file:// page only under a --filesystem grant, and screenshots its text or Chrome's not-found error."
  "#!/usr/bin/env bash
grants=()
for a in \"$@\"; do case \"$a\" in --user-data-dir=*) profile=${a#*=};; --screenshot=*) out=${a#*=};;
  --filesystem=*) g=${a#*=}; grants+=(\"${g%:ro}\");; file://*) page=${a#file://};; esac; done
mkdir -p \"$profile\"; echo \"$profile\" >> \"$FAKE_CHROME_LOG\"
setsid -f bash -c 'echo $$ >> \"$1\"; trap \"\" TERM; exec -a \"fake-chrome $0\" sleep 600' \"$profile\" \"$FAKE_CHROME_PIDS\"
bash -c 'echo $$ >> \"$1\"; trap \"\" TERM; exec -a \"fake-chrome $0\" sleep 600' \"$profile\" \"$FAKE_CHROME_PIDS\" &
if [ -n \"$page\" ]; then
  for g in \"${grants[@]}\"; do case \"$page\" in \"$g\"/*) cat \"$page\" > \"$out\"; exit;; esac; done
  echo ERR_FILE_NOT_FOUND > \"$out\"; exit
fi
case \"$*\" in *hang*) wait;; *) printf png > \"$out\";; esac
")

(deftest shot-leaves-no-chrome-or-profile-behind
  (let [bin (fs/create-temp-dir {:prefix "varv-fake-flatpak"})
        log (str (fs/path bin "profiles"))
        pids (str (fs/path bin "pids"))
        _ (spit (str (fs/path bin "flatpak")) fake-flatpak)
        _ (fs/set-posix-file-permissions (fs/path bin "flatpak") "rwx------")
        s (session/new-session {:dir (str (fs/create-temp-dir {:prefix "varv-shot-test"}))
                                :init hermetic/init-file
                                :cwd hermetic/varv-dir
                                :env {"PATH" (str bin ":" (System/getenv "PATH")) "FAKE_CHROME_LOG" log "FAKE_CHROME_PIDS" pids "VARV_HEAVY_SLOT" "1"}
                                :model (models/default-model)
                                :make-engine models/engine
                                :emit (fn [_])})
        leftovers #(remove str/blank? (str/split-lines (:out (p/shell {:out :string :continue true} "pgrep" "-f" (str "fake-chrome " %)))))
        name (str "varv-shot-test-" (random-uuid))]
    (try
      (is (nil? (session/start-repl! s)))
      (is (str/ends-with? (:value (repl/eval! (:repl @s) (str "(shot \"http://ok/\" :name " (pr-str name) ")") 30000)) (str name ".png\"")))
      (is (str/includes? (:value (repl/eval! (:repl @s) "(with-redefs [varv.env/budget-ms (constantly 1500)] (try (shot \"http://hang/\") (catch Exception e (ex-message e))))" 30000))
                         "timed out"))
      (let [page (str (fs/create-temp-dir {:dir "/tmp" :prefix "varv-shot-page"}) "/page.html")
            _ (spit page "file page ok")
            png (clojure.edn/read-string (:value (repl/eval! (:repl @s) (str "(shot " (pr-str (str "file://" page)) ")") 30000)))]
        (is (= "file page ok" (slurp png)) "shot can read a file:// page under /tmp")
        (fs/delete-if-exists png)
        (fs/delete-tree (fs/parent page)))
      (let [profiles (str/split-lines (slurp log))]
        (is (= 3 (count profiles)))
        (doseq [profile profiles]
          (is (empty? (leftovers profile)) (str "Chrome processes of " profile " outlived shot"))
          (is (not (fs/exists? profile)) "the profile is removed")))
      (finally
        (session/close! s)
        (when (fs/exists? pids)
          (doseq [pid (remove str/blank? (str/split-lines (slurp pids)))]
            (p/shell {:continue true} "kill" "-KILL" pid)))
        (when (fs/exists? log)
          (doseq [profile (str/split-lines (slurp log))]
            (fs/delete-tree profile)))
        (fs/delete-if-exists (str "/tmp/varv-shots/" name ".png"))
        (fs/delete-tree bin)))))

(deftest memory-search-degrades-gracefully-and-calls-minne-boundary
  (let [tmp (fs/create-temp-dir {:prefix "varv-minne-test"})
        empty-state (fs/path tmp "empty-state")
        ready-state (fs/path tmp "ready-state")
        fake-bin (fs/path tmp "minne")
        _ (fs/create-dirs empty-state)
        _ (fs/create-dirs ready-state)
        _ (spit (str (fs/path ready-state "minne.db")) "")
        _ (spit (str fake-bin) "#!/usr/bin/env bash\nprintf '[minne fts5] args=%s\\n' \"$*\"\n")
        _ (fs/set-posix-file-permissions fake-bin "rwx------")
        s (session-with-deadline 60000)
        run #(session/run-code! s (str (random-uuid)) %)]
    (try
      (is (str/includes? (run "(memory-search \"  \")") "non-empty query"))
      (is (str/includes? (run (str "(memory-search \"zram\" :minne-bin " (pr-str (str (fs/path tmp "missing-minne"))) ")"))
                         "minne CLI not found"))
      (is (str/includes? (run (str "(memory-search \"zram\" :minne-bin " (pr-str (str fake-bin)) " :state-dir " (pr-str (str empty-state)) ")"))
                         "minne index not built yet"))
      (let [out (run (str "(memory-search \"segel netem\" :minne-bin " (pr-str (str fake-bin))
                          " :state-dir " (pr-str (str ready-state))
                          " :limit 3 :budget 800 :mode :fts5 :archived? false)"))]
        (is (str/includes? out "[minne fts5]") out)
        (is (str/includes? out "--limit 3 --budget 800 --caller varv") out)
        (is (str/includes? out "--session ") out)
        (is (str/includes? out "--no-archived") out)
        (is (str/includes? out "-- segel netem") out))
      (finally
        (session/close! s)
        (fs/delete-tree tmp)))))
