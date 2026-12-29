#!/usr/bin/env snabb
(require '[babashka.fs :as fs] '[clojure.string :as str]
         '[clojure.test.check :as tc] '[clojure.test.check.generators :as gen] '[clojure.test.check.properties :as prop])
(load-file (str (fs/parent (fs/real-path *file*)) "/switch.bb"))

(defn mk [root rel text] (let [p (fs/path root rel)] (fs/create-dirs (fs/parent p)) (spit (str p) text) (str p)))

(require '[survivors] '[varv.super.model :as model] '[varv.super.store :as store])

(defn proc! [root pid argv start & [exe]]
  (let [d (str root "/proc/" pid)]
    (fs/create-dirs d)
    (spit (str d "/cmdline") (str (str/join "\u0000" argv) "\u0000"))
    (spit (str d "/stat") (str pid " (x) S 1 " (str/join " " (concat (repeat 18 "0") [start "0"]))))
    (when exe (fs/create-sym-link (str d "/exe") exe))))

(defn finish-run!
  "One switch around varv's own controller store, in ROOT. Three Workers run;
  each of OPS, [op worker], has one finish, lose its session, have varv resume
  it, or have its finished session ended. The switch's snapshot is taken before
  op START. Returns [lost blamed seen]: the sessions running at the snapshot
  that went while their Worker still had work, the ones survive names, and
  which kinds of end the run held."
  [root start ops]
  (let [db-path (str root "/super.db")
        db (store/open db-path)
        state (atom model/empty-state)
        n (atom 0)
        commit! (fn [principal command args]
                  (let [i (swap! n inc)
                        r (store/commit! db @state principal {:id (str "c" i) :command command :args args :token-hash (str "h" i)})]
                    (reset! state (:state r))
                    (:result r)))
        session! (fn [w]
                   (let [pid (+ 100 (swap! n inc))]
                     (proc! root pid ["snabb" "-m" "varv.main" "acp" "--id" (str "super-" w)] pid)
                     pid))
        gone! (fn [pid] (fs/delete-tree (str root "/proc/" pid)))
        opts {:run-dir (str root "/run") :db db-path}
        workers (vec (for [_ (range 3)
                           :let [t (commit! :owner :thread! {:title "t"})
                                 w (:id (commit! :owner :start-worker! {:thread t :workflow :quick :brief "b" :repo "/r"}))]]
                       (do (commit! :controller :worker-running!
                                    {:worker w :conversation (str "super-" w) :wf-run "run" :workspace "/w" :buffer "b" :started-at 0})
                           w)))]
    (try
      (loop [i 0, ops ops, before nil, lost #{}, seen #{}
             ws (into {} (for [w workers] [w {:pid (session! w) :at :work}]))]
        (if (and (nil? before) (or (= i start) (empty? ops)))
          (recur i ops (survivors/snapshot root opts) lost seen
                 (update-vals ws #(assoc % :watched? (some? (:pid %)))))
          (if-let [[op k] (first ops)]
            (let [w (workers k)
                  {:keys [pid at watched?]} (ws w)
                  next! (fn [lost seen m] [lost seen (update ws w merge m)])
                  [lost seen ws]
                  (cond
                    (and (= op :finish) pid (= at :work))
                    (do (commit! [:worker w] :finish-worker! {:worker w :state-after :done :followups []})
                        (next! lost (cond-> seen (and before (not watched?) (lost w)) (conj :lost-then-finished)) {:at :done}))
                    (and (= op :end) pid (= at :done))
                    (do (gone! pid) (next! lost (cond-> seen (and before watched?) (conj :ended-itself)) {:pid nil}))
                    (and (= op :kill) pid (= at :work))
                    (do (gone! pid)
                        (next! (cond-> lost (and before watched?) (conj w)) (cond-> seen (and before watched?) (conj :killed))
                               {:pid nil :watched? false}))
                    (and (= op :resume) (nil? pid) (= at :work))
                    (do (dotimes [t 2] (commit! :controller :health! {:worker w :at t :health {:classification :session-ended :process {} :jobs []}}))
                        (commit! (if (model/auto-resume? (get-in @state [:workers w]) nil) :controller :owner) :resume! {:thread (get-in @state [:workers w :thread])})
                        (next! lost seen {:pid (session! w)}))
                    :else [lost seen ws])]
              (recur (inc i) (rest ops) before lost seen ws))
            [(set (map #(str "varv session super-" %) lost))
             (set (map #(first (str/split % #" \(pid"))
                       (survivors/problems before (survivors/snapshot root opts) (survivors/finished-sessions before db-path))))
             seen])))
      (finally (store/close! db)))))

(def finish-results
  (let [seen (atom #{})
        ops (gen/vector (gen/tuple (gen/frequency [[3 (gen/return :finish)] [3 (gen/return :end)] [2 (gen/return :kill)] [2 (gen/return :resume)]])
                                   (gen/choose 0 2))
                        0 24)
        r (tc/quick-check 120
                          (prop/for-all [start (gen/choose 0 12) ops ops]
                            (let [d (str (fs/create-temp-dir {:prefix "survive-finish"}))]
                              (try (let [[lost blamed s] (finish-run! d start ops)]
                                     (swap! seen into s)
                                     (= lost blamed))
                                   (finally (fs/delete-tree d)))))
                          :seed (or (some-> (System/getenv "SURVIVE_SEED") parse-long) (System/currentTimeMillis)))]
    (when-not (:pass? r) (println (str "replay with SURVIVE_SEED=" (:seed r)) (pr-str (get-in r [:shrunk :smallest]) (:result r))))
    [["survive names the sessions that went while their Worker had work, and none whose Worker finished" (:pass? r)]
     [(str "the runs held a session that ended after its Worker finished, a killed one, and one resumed and then finished: " @seen)
      (= #{:ended-itself :killed :lost-then-finished} @seen)]]))

(def survive-results
  (let [d (str (fs/create-temp-dir {:prefix "survive-test"}))
        varv ["snabb" "--config" "/r/projects/varv/bb.edn" "-m" "varv.main"]]
    (proc! d 10 (conj varv "super" "serve") 100)
    (proc! d 11 (conj varv "super" "host") 100)
    (proc! d 13 (conj varv "acp" "--id" "router") 100)
    (proc! d 14 (conj varv "acp" "--id" "super-W1") 100)
    (proc! d 15 ["/gnu/store/x-kaj/bin/kaj" "server"] 100)
    (spit (str d "/proc/15/environ") (str "A=1\u0000XDG_RUNTIME_DIR=" d "\u0000"))
    (proc! d 16 ["/gnu/store/x-kaj/bin/kaj" "server"] 100)
    (spit (str d "/proc/16/environ") "A=1\u0000XDG_RUNTIME_DIR=/tmp/tabf-1/rt\u0000")
    (let [reg (fn [pid m] (spit (str d "/tern/" pid ".edn") (pr-str (assoc m :pid pid))))]
      (fs/create-dirs (str d "/tern"))
      (proc! d 17 ["/gnu/store/x-tern/bin/tern" "notes.org"] 100 "/gnu/store/x-tern/bin/tern")
      (reg 17 {:init "/h/.config/tern/init.clj"})
      (proc! d 20 ["varv"] 100 "/gnu/store/x-tern/bin/tern")
      (reg 20 {:init "/h/.config/tern/init.clj" :varv "inbox"})
      (proc! d 21 ["tern" "--attach" "/run/user/1000/tern/pair-20.sock"] 100 "/gnu/store/x-tern/bin/tern")
      (proc! d 22 ["/gnu/store/x-tern/bin/tern" "/tmp/r/sample.org"] 100 "/gnu/store/x-tern/bin/tern")
      (reg 22 {:init "/tmp/r/home/.config/tern/init.clj"})
      (proc! d 23 ["utkik"] 100 "/gnu/store/x-tern/bin/tern")
      (reg 23 {:init "/h/.config/tern/init.clj" :utkik "inbox"}))
    (proc! d 18 ["/gnu/store/x-roder/bin/roder" "run" "-c" "r.edn"] 100)
    (proc! d 19 ["claude" "--system-prompt" "varv.main super serve; kaj server"] 100)
    (let [opts {:run-dir d :tern-init "/h/.config/tern/init.clj"}
          before (survivors/snapshot d opts)
          by-id (into {} (map (juxt :id :pid)) before)
          r [["survive finds varv, the Router and Workers, the session's kaj, the Tern editor and roder, and no prompt, varv view, test Tern or test kaj"
              (= {"varv-super" 10 "varv-host" 11 "router" 13 "acp:super-W1" 14
                  "kaj-server" 15 "tern" 17 "roder" 18}
                 by-id)]
             ["nothing lost, no problem" (empty? (survivors/problems before before #{}))]
             ["a restarted kaj server or Tern, or a gone Worker, is a problem"
              (let [after (map #(cond-> % (#{"kaj-server" "varv-host" "tern"} (:id %)) (assoc :start "999")) before)
                    after (remove #(= "acp:super-W1" (:id %)) after)]
                (= #{"kaj server" "Tern" "varv session super-W1"}
                   (set (map #(first (str/split % #" \(pid")) (survivors/problems before after #{})))))]
             ["varv-super, varv-host, the Router and roder may restart, but must run again"
              (let [after (map #(cond-> % (#{"varv-super" "varv-host" "router" "roder"} (:id %)) (assoc :pid 99 :start "999")) before)]
                (and (empty? (survivors/problems before after #{}))
                     (= 1 (count (survivors/problems before (remove #(= "router" (:id %)) after) #{})))))]
             ["closing varv's Inbox pair or a test's Tern during the run is no problem; closing the Tern editor is (T433)"
              (let [gone! (fn [pids] (doseq [p pids] (fs/delete-tree (str d "/proc/" p))) (survivors/snapshot d opts))]
                (and (empty? (survivors/problems before (gone! [20 21 22 23]) #{}))
                     (= ["Tern (pid 17) was stopped or restarted"] (survivors/problems before (gone! [17]) #{}))))]]]
      (fs/delete-tree d)
      r)))

(def results
  (let [d (str (fs/create-temp-dir {:prefix "switch-test"}))
        src (str d "/repo") dst (str d "/snap/repo")
        source (slurp (str (fs/parent (fs/real-path *file*)) "/switch.bb"))]
    (mk src "src/main.zig" "x")
    (mk src ".jj/repo/store" "vcs")
    (mk src ".jj-workspaces/agy-tmp/foo" "agent workspace")
    (mk src "zig-out/bin/tern" "built")
    (mk src "local/secret" "top-level only")
    (fs/create-dirs (fs/path src "empty/inner"))
    (let [exe (mk src "run.sh" "#!/bin/sh")] (fs/set-posix-file-permissions exe "rwxr-xr-x"))
    (fs/create-sym-link (fs/path src "rel-link") "src/main.zig")
    (copy-tree! src dst #{})
    (let [r [["a checkout-dir VAR set in the environment is a dev override; unset or blank ones are not"
              (= {"SEGEL_DIR" "/live/segel"}
                 (do (mk d "modules/a.scm" "(define %checkout (checkout-dir \"TERN_DIR\" \"tern\"))")
                     (mk d "modules/b/c.scm" "(define x (checkout-dir \"SEGEL_DIR\"  \"segel\"))")
                     (dev-overrides (str d "/modules") {"SEGEL_DIR" "/live/segel" "TERN_DIR" "" "HOME" "/h"})))]
             ["the snapshot keeps sources, empty dirs, modes and relative links, and drops VCS state and build outputs"
              (and (= "x" (slurp (str dst "/src/main.zig")))
                   (fs/directory? (str dst "/empty/inner"))
                   (fs/executable? (str dst "/run.sh"))
                   (fs/exists? (str dst "/local/secret"))
                   (= "src/main.zig" (str (fs/read-link (str dst "/rel-link"))))
                   (not (fs/exists? (str dst "/.jj")))
                   (not (fs/exists? (str dst "/.jj-workspaces")))
                   (not (fs/exists? (str dst "/zig-out"))))]
             ["TOP-SKIP drops a top-level entry only"
              (let [d2 (str d "/snap2")] (copy-tree! src d2 #{"local" "main.zig"})
                (and (not (fs/exists? (str d2 "/local"))) (fs/exists? (str d2 "/src/main.zig"))))]
             ["a build that is the running system and the newest generation needs no activation"
              (and (not (activate? "/gnu/store/a-system" "/gnu/store/a-system" "/gnu/store/a-system"))
                   (activate? "/gnu/store/b-system" "/gnu/store/a-system" "/gnu/store/a-system")
                   (activate? "/gnu/store/a-system" "/gnu/store/a-system" "/gnu/store/b-system")
                   (activate? "/gnu/store/a-system" nil nil))]
             ["only 404 and 410 count as gone, with the origin's name, and cached store items are skipped"
              (= [["b" "https://a/gone" 404] ["d" "https://a/old" 410]]
                 (missing-sources ["a\thttps://a/ok\tuncached" "b\thttps://a/gone\tuncached"
                                   "c\thttps://a/slow\tuncached" "d\thttps://a/old"
                                   "e\thttps://a/gone\tcached" ""]
                                  {"https://a/ok" 200 "https://a/gone" 404 "https://a/slow" :error "https://a/old" 410}))]
             ["switch.bb has one sudo that may prompt, sudo -v"
              (= ["\"sudo\" \"-v\""] (remove #(str/includes? % "-n") (re-seq #"\"sudo\"\s+[^\s)]+" source)))]
             ["fonts-fingerprint changes when font targets change and returns nil when fontconfig cache is empty"
              (let [fd (str d "/fonts") f1 (mk fd "a/f.ttf" "1") f2 (mk fd "b/f.ttf" "2")
                    fc (str d "/fcache")
                    empty-fp (fonts-fingerprint [f1] fc)
                    _ (mk fc "abc.cache-9" "x")
                    fp1 (fonts-fingerprint [f1] fc)
                    fp2 (fonts-fingerprint [f2] fc)]
                (and (nil? empty-fp) (string? fp1) (not= fp1 fp2)))]]]
      (fs/delete-tree d)
      r)))

(def pin-sync-results
  (let [d (str (fs/create-temp-dir {:prefix "switch-pins-test"}))
        g (str d "/guix")
        jj! (fn [& args]
              (let [{:keys [exit out err]} @(apply p/process {:dir g :out :string :err :string} "jj" "--no-pager" args)]
                (when-not (zero? exit) (throw (ex-info err {})))
                (str/trim out)))
        a (apply str (repeat 40 "a"))
        b (apply str (repeat 40 "b"))
        c (apply str (repeat 40 "c"))
        d1 (apply str (repeat 40 "d"))
        h1 (apply str (repeat 52 "0"))
        h2 (apply str (repeat 52 "1"))]
    (fs/create-dirs g)
    (jj! "git" "init" "--colocate")
    (mk g "checkouts.lock" (checkouts/render [{:name "segel" :commit a :sha256 h1}
                                              {:name "tern" :commit c :sha256 h1}]))
    (jj! "commit" "-m" "base")
    (jj! "bookmark" "set" "master" "-r" "@-")
    (let [skipped (sync-built-pins! g (fn [] nil) (constantly true) {:skip? true})
          offline (sync-built-pins! g (fn [] nil) (constantly true))
          batched (sync-built-pins! g
                                    (fn [] [{:name "segel" :commit b :sha256 h2}
                                            {:name "tern" :commit d1 :sha256 h2}])
                                    (constantly true))
          lock-after (checkouts/read-lock g)
          r [["SKIP_PIN_SYNC skips fetching built pins" (= :skipped (:status skipped))]
             ["unreachable builder skips gracefully without failing switch" (= :unreachable (:status offline))]
             ["sync-built-pins! batches all newer green pins into one jj commit on master"
              (and (= :landed (:status batched))
                   (str/includes? (:message batched) "segel")
                   (str/includes? (:message batched) "tern")
                   (= b (:commit (first lock-after)))
                   (= d1 (:commit (second lock-after))))]]]
      (fs/delete-tree d)
      r)))

(def all-results (concat results survive-results finish-results pin-sync-results))
(doseq [[name ok?] all-results] (println (if ok? "ok  " "FAIL") name))
(System/exit (if (every? second all-results) 0 1))
