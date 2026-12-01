(ns resume-e2e
  "Program resume (OSC 7577, T234) end to end on a throwaway Rex server
  (rexmux.testserver: its own HOME and socket, never yours) with this
  checkout's desktop/configs/rex/init.lua. Panes run the real launchers and
  reporters: Pi with desktop/pi/agent/extensions/rex-resume.ts on a session
  file, desktop/bin/jjui on real jjui, cljsh, bbh inbox (the Rex startup bbh
  tab, which with the tern frontend execs Tern) and rex-ssh over stub tern
  and ssh binaries, and a report as agent-shell.el makes for emacs
  --bbh-resume. Then:
  - a power cut (the server dies first, then its programs): each comes back
    in its pane and directory and reports again, the Inbox in Tern;
  - rex server stop and start: each comes back again, a second generation;
  - a Pi whose session file is gone, an ssh the user quit and a jjui whose
    directory is gone come back as a plain shell.

    bb e2e    (from desktop/build/resume)"
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [resume]
            [rexmux.testserver :as ts]))

(def ^:private checkout (str (fs/canonicalize (fs/path (fs/parent *file*) ".." ".." ".." ".."))))

(def results (atom []))
(defn- check! [name ok & [detail]]
  (swap! results conj {:name name :ok (boolean ok)})
  (println (if ok "PASS" "FAIL") name (if (and detail (not ok)) (str "- " detail) ""))
  ok)

(defn- wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 250) (recur (+ t 250))))))

(defn- stub!
  "A binary at PATH that prints its argv and waits: a launcher that execs it
  under another argv[0] keeps that name, which a script would lose."
  [path]
  (let [c (str path ".c")]
    (spit c "#include <stdio.h>\n#include <unistd.h>\nint main(int c,char**v){printf(\"STUB\");for(int i=0;i<c;i++)printf(\" %s\",v[i]);printf(\"\\n\");fflush(stdout);for(;;)pause();}\n")
    (p/shell "gcc" "-O2" "-o" path c)
    (fs/delete c)))

(def ^:private cljsh-bin
  "cljsh's launcher: CLJSH_BIN, else the checkout's bin (T247)."
  (or (System/getenv "CLJSH_BIN") (str (System/getProperty "user.home") "/projects/cljsh/bin")))

(defn- home!
  "The test HOME: bash's login PATH as Home sets it (stubs first, then this
  checkout's desktop/bin), Pi's agent dir with the extension and a session,
  a bbh conversation, and a jj repo to run jjui in."
  [root]
  (let [stubs (str root "/stubs")
        proj (str root "/proj")
        agent (str root "/.pi/agent")
        sess (str agent "/sessions/--proj--/2026-11-26T10-00-00-000Z_11111111-2222-4333-8444-555555555555.jsonl")
        conv (str root "/.local/share/bbh/conversations/20261126-100000-000")]
    (doseq [d [stubs proj (str agent "/extensions") (fs/parent sess) conv (str root "/jj")]] (fs/create-dirs d))
    (doseq [n ["ssh" "emacsclient" "emacs" "tern"]] (stub! (str stubs "/" n)))
    (fs/copy (str checkout "/desktop/pi/agent/extensions/rex-resume.ts") (str agent "/extensions/rex-resume.ts"))
    (spit (str agent "/settings.json") "{\"quietStartup\": true}")
    (spit sess (json/generate-string {:type "session" :version 3 :id "11111111-2222-4333-8444-555555555555"
                                      :timestamp "2026-11-26T10:00:00.000Z" :cwd proj}))
    (spit (str conv "/messages.jsonl") "")
    (p/shell {:dir (str root "/jj") :out :string :err :string} "jj" "git" "init")
    (spit (str root "/.bash_profile")
          (str "export PATH=" stubs ":" checkout "/desktop/bin:" cljsh-bin ":" (System/getenv "PATH") "\n"
               "export BBH_EMACS_SERVER=resume-e2e-none BBH_FRONTEND=tern\n"))
    {:proj proj :sess sess :conv conv :jj (str root "/jj")}))

(defn- start! [root]
  (ts/start! {:root root :restore true :config (slurp (str checkout "/desktop/configs/rex/init.lua"))}))

(defn- call [s block method]
  (json/parse-string (:out (ts/rex! s "block" "call" "-b" block method)) true))
(defn- records [s block] (:records (call s block "program_resume_records")))
(defn- trusted [s block] (some #(when (and (:chosen %) (:trusted %)) (:command %)) (records s block)))
(defn- screen [s block] (:out (ts/rex! s "capture" "-b" block)))
(defn- cwd [s block] (get-in (call s block "process") [:child :cwd]))

(defn- pane! [s label dir line]
  (let [b (-> (ts/rex! s "new" label "--cwd" dir "--json") :out (json/parse-string true) :initial_windows first :block_ids first)]
    (wait-for 5000 #(re-find #"\$ $" (str/trimr (screen s b))))
    (ts/rex! s "send" "-b" b (str line "\n"))
    b))

(defn- emacs-line
  "What agent-shell.el does in emacs-bbh: report emacs --bbh-resume CONV for
  this pane's Emacs, here a stub named emacs, through resume.clj."
  [conv]
  (str "bb -cp " checkout "/desktop/lib -e '(require (quote resume)) (resume/exec! {:argv [\"emacs\" \"--bbh-resume\" \"" conv
       "\"] :arg0 \"emacs\" :report {:argv [\"emacs\" \"--bbh-resume\" \"" conv "\"]}})'"))

(def programs
  "Each pane: what it runs, and the command Rex should hold for it."
  [{:label "pi" :line (fn [h] (str "pi --session " (:sess h))) :want (fn [h] ["pi" "--session" (:sess h)])}
   {:label "jjui" :dir :jj :line (fn [_] "jjui") :want (fn [_] ["jjui"])}
   {:label "inbox" :line (fn [_] "bbh inbox") :want (fn [_] ["bbh" "inbox"])}
   {:label "ssh" :line (fn [_] "rex-ssh guix-builder") :want (fn [_] ["rex-ssh" "guix-builder"])}
   {:label "cljsh" :line (fn [_] "cljsh") :want (fn [_] ["cljsh"])}
   {:label "bbh" :line (fn [h] (emacs-line (:conv h))) :want (fn [h] ["emacs" "--bbh-resume" (:conv h)])}])

(defn- all-back? [s panes h]
  (every? (fn [{:keys [want block dir]}] (and (= (want h) (trusted s block)) (= dir (cwd s block)))) panes))

(defn run! []
  (let [root (str (fs/create-temp-dir {:prefix "resume-e2e-"}))
        h (home! root)
        s (atom (start! root))]
    (try
      (let [panes (vec (for [{:keys [label line dir] :as pr} programs
                             :let [d (if dir (dir h) (:proj h))]]
                         (assoc pr :dir d :block (pane! @s label d (line h)))))
            ;; agent-shell.el's report is a one-off here: its stub does not report again.
            reporting (remove #(= "bbh" (:label %)) panes)]
        (check! "each program's report is accepted and trusted" (wait-for 20000 #(all-back? @s panes h))
                (pr-str (map #(trusted @s (:block %)) panes)))
        (ts/kill! @s)
        (reset! s (start! root))
        (check! "after a power cut each program is back in its pane and directory, and reported again"
                (wait-for 20000 #(all-back? @s reporting h)) (pr-str (map #(vector (trusted @s (:block %)) (cwd @s (:block %))) reporting)))
        (check! "after a power cut the bbh inbox is back in Tern"
                ;; Tern runs as bbh with no arguments; the Emacs frontend's emacsclient has several.
                (wait-for 10000 #(some #{"STUB bbh"} (map str/trim (str/split-lines (screen @s (:block (nth panes 2)))))))
                (screen @s (:block (nth panes 2))))
        (check! "after a power cut Emacs is back on its bbh conversation"
                (wait-for 10000 #(str/includes? (str/replace (screen @s (:block (last panes))) "\n" "") (str "STUB emacs --bbh-resume " (:conv h))))
                (screen @s (:block (last panes))))
        (ts/rex! @s "server" "stop")
        (deref (:proc @s) 10000 nil)
        (reset! s (start! root))
        (check! "after rex server stop and start they are back again, a second generation"
                (wait-for 20000 #(all-back? @s reporting h)) (pr-str (map #(trusted @s (:block %)) reporting)))
        ;; Gone state: each pane must come back as a plain shell.
        (let [[pi jj _ ssh] panes]
          (fs/delete (:sess h))
          (fs/delete-tree (:jj h))
          (ts/rex! @s "send" "-b" (:block ssh) "\u0003")
          (check! "an ssh the user quits drops its record" (wait-for 8000 #(empty? (records @s (:block ssh)))))
          (ts/kill! @s)
          (reset! s (start! root))
          (Thread/sleep 6000)
          (doseq [[what pane] [["a Pi whose session file is gone" pi] ["a jjui whose directory is gone" jj] ["an ssh the user quit" ssh]]]
            (check! (str what " comes back as a plain shell")
                    (let [proc (call @s (:block pane) "process")]
                      (= (get-in proc [:child :pid]) (get-in proc [:foreground :pid])))
                    (pr-str (call @s (:block pane) "process"))))
          (check! "the Pi pane's shell is in Pi's directory" (= (:proj h) (cwd @s (:block pi))))))
      (catch Throwable e (check! "no exception" false (ex-message e)))
      (finally (ts/stop! @s)))
    (every? :ok @results)))

(defn -main [& _]
  (System/exit (if (run!) 0 1)))
