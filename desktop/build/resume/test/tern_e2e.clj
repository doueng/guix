(ns tern-e2e
  "Tern resumed by Rex (OSC 7577, T483) on a throwaway Rex server
  (rexmux.testserver: its own HOME and socket, never yours) with this
  checkout's desktop/configs/rex/init.lua and a real Tern (TERN_BIN, else
  tern on PATH):
  - Tern on two files reports tern --resume FILE in its directory, and Rex
    trusts it; a Tern whose state file lies outside ~/.local/state/tern/resume
    is recorded but not trusted;
  - a power cut (the server dies first, then its programs): the trusted Tern
    comes back in its pane and directory on the same files, the file it was
    in current at the line it was on, and reports again; the untrusted one
    comes back as a plain shell;
  - :q drops the record, so the next power cut brings back a shell.

    snabb tern-e2e    (from desktop/build/resume; TERN_BIN=path for a build)"
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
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

(defn- tern-bin []
  (or (not-empty (System/getenv "TERN_BIN")) (some-> (fs/which "tern") str)))

(defn- home!
  "The test HOME: Tern first on PATH (as tern, so its argv0 names it), the
  state directory Home has, and a project with two files."
  [root]
  (let [bin (str root "/bin") proj (str root "/proj")]
    (fs/create-dirs bin) (fs/create-dirs proj)
    (fs/create-sym-link (str bin "/tern") (str (fs/canonicalize (tern-bin))))
    (spit (str proj "/a.txt") (str/join "\n" (map #(str "alpha" %) (range 1 10))))
    (spit (str proj "/b.txt") (str/join "\n" (map #(str "beta" %) (range 1 10))))
    (spit (str root "/.bash_profile")
          (str "export PATH=" bin ":" (System/getenv "PATH") "\n"
               "export XDG_STATE_HOME=" root "/.local/state TERN_LEADER=/dev/null\n"))
    {:proj proj :state (str root "/.local/state/tern/resume")}))

(defn- start! [root]
  (ts/start! {:root root :restore true :config (slurp (str checkout "/desktop/configs/rex/init.lua"))}))

(defn- call [s block method]
  (json/parse-string (:out (ts/rex! s "block" "call" "-b" block method)) true))
(defn- records [s block] (:records (call s block "program_resume_records")))
(defn- trusted [s block] (some #(when (and (:chosen %) (:trusted %)) (:command %)) (records s block)))
(defn- screen [s block] (:out (ts/rex! s "capture" "-b" block)))
(defn- cwd [s block] (get-in (call s block "process") [:child :cwd]))
(defn- bare-shell? [s block]
  (let [proc (call s block "process")]
    (= (get-in proc [:child :pid]) (get-in proc [:foreground :pid]))))

(defn- pane! [s label dir line]
  (let [b (-> (ts/rex! s "new" label "--cwd" dir "--json") :out (json/parse-string true) :initial_windows first :block_ids first)]
    (wait-for 5000 #(re-find #"\$ $" (str/trimr (screen s b))))
    (ts/rex! s "send" "-b" b (str line "\n"))
    b))

(defn- session [f] (try (edn/read-string (slurp f)) (catch Exception _ nil)))

(defn run! []
  (if-not (tern-bin)
    (do (println "tern-e2e: no Tern (TERN_BIN or tern on PATH)") false)
    (let [root (str (fs/create-temp-dir {:prefix "tern-e2e-"}))
          h (home! root)
          s (atom (start! root))]
      (try
        (let [b (pane! @s "tern" (:proj h) "tern a.txt b.txt")
              other (str root "/elsewhere")
              u (pane! @s "untrusted" (:proj h) (str "XDG_STATE_HOME=" other " tern a.txt"))
              cmd (wait-for 20000 #(trusted @s b))
              f (nth cmd 2 nil)]
          (check! "Rex trusts Tern's report: tern --resume FILE under ~/.local/state/tern/resume"
                  (and (= ["tern" "--resume"] (take 2 cmd)) (str/starts-with? (str f) (str (:state h) "/")))
                  (pr-str (records @s b)))
          (check! "a Tern whose state file is elsewhere is recorded but not trusted"
                  (wait-for 10000 #(and (seq (records @s u)) (nil? (trusted @s u))))
                  (pr-str (records @s u)))
          ;; In b.txt (the last opened), on its third line.
          (ts/rex! @s "send" "-b" b "jj")
          (check! "Tern's state file follows its cursor"
                  (wait-for 8000 #(let [ss (session f)]
                                    (and (str/ends-with? (str (:current ss)) "/b.txt")
                                         (= (count "beta1\nbeta2\n") (:cursor (first (filter (fn [x] (= (:current ss) (:path x))) (:files ss))))))))
                  (pr-str (session f)))
          (ts/kill! @s)
          (reset! s (start! root))
          (check! "after a power cut Rex resumes Tern in its pane and directory, and it reports again"
                  (wait-for 20000 #(and (= cmd (trusted @s b)) (= (:proj h) (cwd @s b)) (not (bare-shell? @s b))))
                  (pr-str [(records @s b) (cwd @s b)]))
          (check! "the resumed Tern shows b.txt" (wait-for 8000 #(str/includes? (screen @s b) "beta2")) (screen @s b))
          (ts/rex! @s "send" "-b" b "j")
          (check! "the resumed Tern is on the line it was on (j moves on to line 4)"
                  (wait-for 8000 #(= (count "beta1\nbeta2\nbeta3\n")
                                     (:cursor (first (filter (fn [x] (str/ends-with? (:path x) "/b.txt")) (:files (session f)))))))
                  (pr-str (session f)))
          (check! "both files are open again" (= 2 (count (:files (session f)))) (pr-str (session f)))
          (check! "the untrusted Tern comes back as a plain shell" (wait-for 8000 #(bare-shell? @s u))
                  (pr-str (call @s u "process")))
          ;; :q is the user ending Tern: the record and the state file go.
          (ts/rex! @s "send" "-b" b "\u001b")
          (Thread/sleep 300)
          (ts/rex! @s "send" "-b" b ":qa!\r")
          (check! ":q drops Tern's record" (wait-for 8000 #(empty? (records @s b))) (pr-str (records @s b)))
          (check! ":q deletes the state file" (not (fs/exists? f)))
          (ts/kill! @s)
          (reset! s (start! root))
          (Thread/sleep 6000)
          (check! "after :q a power cut brings back a plain shell" (bare-shell? @s b) (pr-str (call @s b "process"))))
        (catch Throwable e (check! "no exception" false (ex-message e)))
        (finally (ts/stop! @s) (fs/delete-tree root)))
      (every? :ok @results))))

(defn -main [& _]
  (System/exit (if (run!) 0 1)))
