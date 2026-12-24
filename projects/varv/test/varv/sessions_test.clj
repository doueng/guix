(ns varv.sessions-test
  "Reaping finished Workers' sessions (T108 item 1), the machine-wide
  heavy-job slot (item 3) and the health pass's machine log (item 7)."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [varv.heavy :as heavy]
            [varv.hermetic :as hermetic]
            [varv.props :as props]
            [varv.super :as super]
            [varv.super.client :as client]
            [varv.super.process :as process]
            [varv.super.sessions :as sessions]
            [varv.super.store :as store]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(use-fixtures :once hermetic/fixture)

(defn- wait-for [pred ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [] (cond (pred) true
                   (> (System/currentTimeMillis) end) false
                   :else (do (Thread/sleep 20) (recur))))))

(deftest a-session-is-found-by-its-acp-argv
  (is (= "super-W7" (sessions/conversation-of ["bb" "--config" "x/bb.edn" "-m" "varv.main" "acp" "--id" "super-W7"])))
  (is (= "router" (sessions/conversation-of ["bb" "-Xmx64m" "--config" "x/bb.edn" "-m" "varv.main" "acp" "--id" "router"])))
  (is (nil? (sessions/conversation-of ["bb" "-m" "varv.main" "super" "serve" "--id" "x"]))))

(def ^:private state
  {:workers {"W1" {:id "W1" :state :working :conversation "super-W1"}
             "W2" {:id "W2" :state :done :conversation "super-W2"}
             "W3" {:id "W3" :state :failed :conversation "super-W3"}
             "W4" {:id "W4" :state :cancelled :conversation "super-W4"}}})

(defn- s [conversation pid] {:pid pid :start "1" :conversation conversation})

(deftest only-an-ended-workers-own-idle-session-is-reaped
  (let [live [(s "super-W1" 1) (s "super-W2" 2) (s "super-W3" 3) (s "super-W4" 4) (s "router" 5) (s "super-W9" 9)]
        agents {"super-W1" {:pid 1} "super-W2" {:pid 2} "super-W3" {:pid 3 :busy true} "super-W4" {:pid 40} "router" {:pid 5}}
        {:keys [kill stale since]} (sessions/plan state live agents {} 1000 600000)]
    (is (= ["super-W2"] (map :conversation kill)) "W1 runs, W3 is in a turn, W4's agent.json names another process")
    (is (= ["super-W2" "super-W3"] (map :conversation stale)) "the Router and an unknown conversation are never stale")
    (is (= {"super-W2" 1000 "super-W3" 1000} since))
    (testing "a turn gets the grace from when it was first seen stale"
      (is (= ["super-W2"] (map :conversation (:kill (sessions/plan state live agents since 600999 600000)))))
      (is (= ["super-W2" "super-W3"] (map :conversation (:kill (sessions/plan state live agents since 601000 600000))))))
    (is (= {:sessions 6 :worker-sessions 3 :active-workers 1 :stale ["super-W2"] :reaped ["super-W3"]}
           (sessions/report state live agents [(s "super-W2" 2)] ["super-W3"]))
        "W4's process is not its announced session, so it is not counted as a Worker's")))

(defn- step
  "World W after random choice [K N]: Workers start, end, resume and turn;
  time passes; a health pass runs the controller's plan with GRACE and checks
  that active, foreign-pid, missing-agent, router, and busy-within-grace
  sessions survive while stale idle or past-grace sessions are killed."
  [{:keys [workers sessions busy since now grace foreign missing-agent] :as w} [k n]]
  (let [ids (vec (sort (keys workers)))
        id (when (seq ids) (nth ids (mod n (count ids))))
        conv #(str "super-" %)]
    (case k
      :start (let [id (str "W" (inc (count workers)))
                   c (conv id)]
               (-> w (assoc-in [:workers id] {:id id :state :working :conversation c})
                   (assoc-in [:sessions c] {:pid (+ 100 (count workers)) :start "1" :conversation c})
                   (cond-> (zero? (mod n 7)) (update :foreign conj c)
                           (= 1 (mod n 7)) (update :missing-agent conj c))))
      :end (if (and id (= :working (get-in workers [id :state])))
             (-> w (assoc-in [:workers id :state] ([:done :failed :cancelled] (mod n 3)))
                 (update :ended assoc (conv id) now))
             w)
      :resume (if (and id (not= :working (get-in workers [id :state])))
                (-> w (assoc-in [:workers id :state] :working)
                    (update :ended dissoc (conv id))
                    (update :foreign disj (conv id))
                    (update :missing-agent disj (conv id))
                    (assoc-in [:sessions (conv id)] {:pid (+ 1000 now) :start "1" :conversation (conv id)}))
                w)
      :turn (if (and id (get sessions (conv id))) (update w :busy (if (busy (conv id)) disj conj) (conv id)) w)
      :tick (update w :now + (inc (mod n 30)))
      :pass (let [st {:workers workers}
                  all-sessions (assoc sessions "router" {:pid 1 :start "1" :conversation "router"})
                  agents (into {"router" {:pid 1 :busy false}}
                               (keep (fn [[c sess]]
                                       (when-not (missing-agent c)
                                         [c {:pid (if (foreign c) (+ 99999 (:pid sess)) (:pid sess))
                                             :busy (contains? busy c)}])))
                               sessions)
                  {:keys [kill stale] since' :since} (sessions/plan st (vals all-sessions) agents since now grace)
                  killed (set (map :conversation kill))
                  stale-set (set (map :conversation stale))
                  problems (cond-> []
                             (contains? killed "router") (conj [:killed-router])
                             (some foreign killed) (conj [:killed-foreign-pid (filter foreign killed)])
                             (some missing-agent killed) (conj [:killed-missing-agent (filter missing-agent killed)])
                             (some #(sessions/holds-session? (get workers (str/replace % "super-" ""))) killed)
                             (conj [:killed-active-worker])
                             ;; Busy stale session strictly before grace MUST survive!
                             (some (fn [c] (and (busy c) (< (- now (get since' c now)) grace))) killed)
                             (conj [:killed-busy-before-grace killed now since' grace])
                             ;; Busy stale session at or after grace MUST be killed!
                             (some (fn [c] (and (stale-set c) (busy c) (>= (- now (get since' c now)) grace) (not (killed c)))) stale-set)
                             (conj [:busy-past-grace-survived stale-set killed now since' grace]))]
              (props/reached! :router-survived (not (contains? killed "router")))
              (props/reached! :foreign-pid-survived (some #(and (not (sessions/holds-session? (get workers (str/replace % "super-" "")))) (not (killed %))) (filter foreign (keys sessions))))
              (props/reached! :missing-agent-survived (some #(and (not (sessions/holds-session? (get workers (str/replace % "super-" "")))) (not (killed %))) (filter missing-agent (keys sessions))))
              (props/reached! :busy-survived-before-grace (some #(and (busy %) (< (- now (get since' % now)) grace) (not (killed %))) stale-set))
              (props/reached! :busy-killed-after-grace (some #(and (busy %) (>= (- now (get since' % now)) grace)) killed))
              (props/reached! :idle-stale-killed (some #(not (busy %)) killed))
              (-> w
                  (assoc :sessions (apply dissoc sessions killed) :since (apply dissoc since' killed))
                  (update :problems into problems))))))

(def ^:private choice
  (gen/tuple (gen/frequency [[2 (gen/return :start)] [2 (gen/return :end)] [1 (gen/return :resume)]
                             [3 (gen/return :turn)] [3 (gen/return :tick)] [3 (gen/return :pass)]])
             gen/nat))

(defn- check-sessions [grace choices]
  (let [w0 {:workers {} :sessions {} :busy #{} :since {} :ended {} :foreign #{} :missing-agent #{} :now 0 :grace grace :problems []}
        w (reduce step w0 choices)
        w (-> w (step [:pass 0]) (update :now + grace) (step [:pass 0]))
        survivors (for [[c _] (:sessions w)
                        :when (and (not ((:foreign w) c))
                                   (not ((:missing-agent w) c))
                                   (not (sessions/holds-session? (get-in w [:workers (str/replace c "super-" "")]))))]
                    [:stale-survived c])]
    (seq (concat (:problems w) survivors))))

(deftest ^:prop no-session-outlives-its-worker
  (props/check "session reaping" 200
               (prop/for-all [grace (gen/choose 10 100)
                              choices (gen/vector choice 0 60)]
                 (nil? (check-sessions grace choices)))
               :explain check-sessions
               :reach #{:router-survived :foreign-pid-survived :missing-agent-survived
                        :busy-survived-before-grace :busy-killed-after-grace :idle-stale-killed}))

(defn- session-group!
  "A process group standing in for a session, its leader and a child each a
  sleep, and a sleep in a group of its own inside its session, as a browser a
  test starts, as {:pid :start :other {:pid :start}}."
  []
  (let [pid-file (str (fs/create-temp-file))
        other-file (str (fs/create-temp-file))
        _ (p/shell "setsid" "-f" "bash" "-c" (str "echo $$ > " pid-file "; sleep 60 & set -m; sleep 60 & echo $! > " other-file
                                                "; set +m; exec sleep 60"))
        _ (wait-for #(seq (str/trim (slurp pid-file))) 3000)
        pid (parse-long (str/trim (slurp pid-file)))]
    (wait-for #(process/identity-of pid) 3000)
    (wait-for #(seq (str/trim (slurp other-file))) 3000)
    (assoc (process/identity-of pid) :other (process/identity-of (parse-long (str/trim (slurp other-file)))))))

(deftest a-workers-session-is-killed-when-it-ends-and-its-buffer-is-ended-first
  (let [dir (str (fs/create-temp-dir {:prefix "varv-super"}))
        conversations (str (fs/create-temp-dir {:prefix "varv-super-conv"}))
        ws (str (fs/create-temp-dir {:prefix "varv-super-ws"}))
        group (atom nil)
        ended (atom [])
        swept (atom [])
        c (super/start! {:dir dir :conversations conversations :scan-ms 10
                         :launch {:workspace! (fn [_ w] (str (fs/create-dirs (fs/path ws (str (:thread w) "-" (:generation w))))))
                                  :open! (fn [{:keys [conversation]}]
                                           (let [g (session-group!)]
                                             (reset! group g)
                                             (spit (str (fs/path conversations conversation "agent.json"))
                                                   (json/generate-string (assoc g :busy false))))
                                           "buf")
                                  :land! (fn [_] {:landed nil}) :retire! (constantly nil) :release! (constantly nil)}
                         :sessions {:live #(if-let [g @group] [(assoc g :conversation "super-W1")] [])
                                    :end! #(swap! ended conj (:conversation %))
                                    :sweep! (fn [conversations] (swap! swept conj (vec conversations))
                                              {:shells-ended 0 :timers-swept 2 :mail-timers 1})
                                    :machine (constantly {:mem-available-mb 4000 :swap-used-mb 100})}})]
    (try
      (client/call! dir {:command :thread! :args {:title "reap me"}})
      (client/call! dir {:command :start-worker! :args {:thread "T1" :workflow :investigation :brief "look" :repo (str (fs/home))}})
      (is (wait-for #(= :working (get-in @(:state c) [:workers "W1" :state])) 5000))
      (let [g @group]
        (is (process/matches? g))
        (super/observe-machine! c)
        (is (process/matches? g) "a running Worker's session stays")
        (is (= {:sessions 1 :worker-sessions 1 :active-workers 1 :stale [] :mem-available-mb 4000 :swap-used-mb 100}
               (select-keys @(:machine c) [:sessions :worker-sessions :active-workers :stale :mem-available-mb :swap-used-mb])))
        (client/call! dir {:command :finish-worker! :args {:worker "W1" :state-after :failed :reason "test"}})
        (is (wait-for #(not (process/matches? g)) 10000) "the session dies once its Worker ended")
        (is (= ["super-W1"] @ended) "the host was told first, so the session does not respawn")
        (is (= "" (str/trim (:out (p/shell {:out :string :continue true} "pgrep" "-g" (str (:pid g))))))
            "nothing is left in its process group")
        (is (some? (:other g)))
        (is (wait-for #(not (process/matches? (:other g))) 3000) "nor in another group of its session (T184)")
        (super/observe-machine! c)
        (is (= 0 (:active-workers @(:machine c))))
        (is (= [] (first @swept)) "no Worker had ended at the first pass")
        (is (= ["super-W1"] (last @swept)) "the host is told which Workers ended, to end their sessions")
        (is (= {:mail-timers 1 :timers-swept 2} (select-keys @(:machine c) [:mail-timers :timers-swept]))
            "the health event counts the host's mailbox timers")
        (is (some #(= :machine-observed (:kind %)) (store/events (:db c))) "the health pass logs the machine")
        (is (= (:machine (:ok (client/call! dir {:command :sections}))) @(:machine c)) "varv super list shows it"))
      (finally
        (super/stop! c)
        (some-> @group :pid (#(p/shell {:continue true :err :discard} "kill" "-KILL" "--" (str "-" %))))
        (some-> @group :other :pid (#(p/shell {:continue true :err :discard} "kill" "-KILL" "--" (str "-" %))))))))

(deftest a-pid-that-does-not-lead-its-group-is-never-signalled
  (let [proc (p/process "sleep" "30")
        id (process/identity-of (.pid (:proc proc)))]
    (try
      (is (false? (sessions/kill! id :grace-ms 100)))
      (is (process/matches? id))
      (finally (p/destroy proc)))))

(deftest the-list-line-counts-mailbox-timers
  (is (= "4000 MB available, 1200 MB swap used; 5 sessions live, 3 of them Workers' for 2 active Workers; 3 mailbox timers (69 leftover cancelled)"
         (client/machine-line {:mem-available-mb 4000 :swap-used-mb 1200 :sessions 5 :worker-sessions 3 :active-workers 2 :mail-timers 3 :timers-swept 69}))))

(deftest the-list-line-names-stale-sessions
  (is (= "4000 MB available, 1200 MB swap used; 5 sessions live, 3 of them Workers' for 2 active Workers; stale: super-W9"
         (client/machine-line {:mem-available-mb 4000 :swap-used-mb 1200 :sessions 5 :worker-sessions 3 :active-workers 2 :stale ["super-W9"]}))))

(deftest the-list-line-names-the-last-earlyoom-kill
  (is (= "4000 MB available, 1200 MB swap used; 5 sessions live, 3 of them Workers' for 2 active Workers; last earlyoom kill: 2026-11-12T21:00:00+0000 pid=7 uid=1000 name=bb"
         (client/machine-line {:mem-available-mb 4000 :swap-used-mb 1200 :sessions 5 :worker-sessions 3 :active-workers 2
                               :earlyoom-last "2026-11-12T21:00:00+0000 pid=7 uid=1000 name=bb"}))))

(deftest the-last-earlyoom-kill-is-the-log's-last-line
  (let [f (fs/create-temp-file)]
    (try
      (is (nil? (sessions/last-earlyoom-kill (str f))))
      (spit (str f) "t1 pid=1 uid=0 name=a\nt2 pid=2 uid=1000 name=bb\n")
      (is (= "t2 pid=2 uid=1000 name=bb" (sessions/last-earlyoom-kill (str f))))
      (is (nil? (sessions/last-earlyoom-kill "/nonexistent/earlyoom-kills.log")))
      (finally (fs/delete-if-exists f)))))

(deftest heavy-commands-are-recognized
  (doseq [cmd ["bb test" "snabb test" "snabb verify:quint" "cd desktop/build/varv && bb test:tern" "make verify" "make test ONLY=roder" "make home" "guix home reconfigure h.scm" "guix system -L modules build c.scm" "guix pull"
               "guix system reconfigure c.scm" "bb verify:quint" "bb eval:replay run1" "flatpak run com.google.Chrome --headless" "quint verify super.qnt"
               "./check.sh" "dev/check.sh" "zig build test" "zig test src/main.zig" "scripts/cargo test --workspace" "npm test" "npm run check"
               "pytest tests/test_rex_netem.py -k slow_clients" "cd segel-netem && .venv/bin/pytest -x" "python -m pytest" "python3.11 -u -m pytest -q"
               "uv run pytest" "cargo test -- --help" "./check.sh --help" "snabb test --help" "bash -x check.sh" "make test LIST=" "zig test src/main.zig -l c"]]
    ;; Run from / , where no check.sh carries the self marker.
    (is (heavy/heavy? cmd :dir "/") cmd))
  (doseq [cmd ["make lint" "jj log" "bb lint" "guix describe" "bb testing" "make status" "make refresh" "wf status" "python script.py" "pip install pytest-xdist"
               ;; T616: builds offload (guix-daemon --max-jobs=0), and commands that only print or plan
               "guix build -f x.scm" "guix build -L modules -e '(@ (engstrand packages tern) tern)'" "guix package -i hello"
               "guix system describe" "guix home list-generations" "guix pull -l" "guix system reconfigure -n c.scm"
               "make test LIST=1" "make -n switch" "zig build -l" "cargo test --help" "bash -n check.sh" "chromium --version"]]
    (is (not (heavy/heavy? cmd :dir "/")) cmd)))

(deftest screenshots-take-the-light-slot-and-message-text-takes-none
  (doseq [cmd ["timeout 90 flatpak run com.google.Chrome --headless=new --screenshot=/tmp/a.png http://x"
               "chromium --headless --print-to-pdf=/tmp/a.pdf http://x"]]
    (is (= :light (heavy/slot-kind cmd)) cmd))
  (doseq [cmd ["flatpak run com.google.Chrome --remote-debugging-port=9222"
               "make test && chromium --headless --screenshot=/tmp/a.png x"]]
    (is (= :heavy (heavy/slot-kind cmd)) cmd))
  (doseq [cmd ["wf attest --claim 'guix make test green; bb test passes'"
               "wf set --check \"bb desktop/build/updates/test.bb && (cd x && bb test)\""
               "jj describe -m '[T359] varv tests: make test in the heavy slot'"
               "jj commit -m \"guix build -f x.scm works\""
               "cat check.sh" "rg -n 'zig build' src" "grep -n 'make test' Makefile"
               "bash -c 'jj commit -m '\\''run check.sh'\\'''" "jj describe -m 'it don'\\''t break make test'"]]
    (is (nil? (heavy/slot-kind cmd)) cmd))
  (is (= :heavy (heavy/slot-kind "wf attest --claim 'x' && make test")) "a heavy command after the message still counts"))

(deftest a-screenshot-waits-only-for-other-screenshots
  (let [tmp (fs/create-temp-dir)
        lock (str (fs/path tmp "heavy.lock"))
        req (fs/create-dirs (fs/path tmp "req"))
        run #(p/process {:out :string :err :string :extra-env {"OBS_DIR" (str (fs/path tmp "obs"))}}
                        "bash" "-c" (heavy/wrap %1 :who %2 :lock lock :timeout-s %3 :kind %4 :requests (str req)))
        build (run "sleep 2" "W1" 10 :heavy)]
    (is (wait-for #(fs/exists? (heavy/holder-file lock)) 3000))
    (let [shot1 (run "sleep 1; echo $VARV_LIGHT_SLOT" "W2" 0 :light)]
      (is (wait-for #(fs/exists? (heavy/holder-file (heavy/light-lock-file lock))) 3000))
      (let [shot2 @(run "echo never" "W3" 0 :light)]
        (is (= {:exit 0 :out "1\n"} (select-keys @shot1 [:exit :out])) "it ran while the build held the heavy slot")
        (is (= 75 (:exit shot2)) "a second screenshot waits for the first")
        (is (str/includes? (:err shot2) "waiting for the screenshot slot held by W2"))))
    @build
    (is (= 1 (count (fs/glob req "heavy-*"))) "only the build asks for the memory cap")))

(def ^:private no-room
  "A meminfo path that does not exist, so the second heavy slot stays shut and
  these tests see one slot whatever the machine has free."
  "/nonexistent/meminfo")

(deftest the-expected-wait-comes-from-past-holds
  (is (nil? (heavy/estimate {:durations [] :elapsed-ms 1000 :ahead 0})))
  (is (= {:ms 0 :mean 2000 :holds 2 :overrun false} (heavy/estimate {:durations [1000 3000] :elapsed-ms nil :ahead 0})) "free and nobody ahead")
  (is (= 40000 (:ms (heavy/estimate {:durations [10000 50000 70000] :elapsed-ms 30000 :ahead 0})))
      "the holder ran 30 s, and past holds that ran longer had 20 s or 40 s left: the median of those")
  (is (= (+ 40000 (* 2 43333)) (:ms (heavy/estimate {:durations [10000 50000 70000] :elapsed-ms 30000 :ahead 2})))
      "each waiter ahead adds a mean hold")
  (is (:overrun (heavy/estimate {:durations [1000] :elapsed-ms 5000 :ahead 0})))
  (is (re-find #"expected wait about 1m30s \(mean hold 45s over the last 2 holds\)"
               (heavy/estimate-text {:ms 90000 :mean 45000 :holds 2})))
  (is (re-find #"unknown" (heavy/estimate-text nil))))

(deftest a-waiter-is-told-the-queue-and-the-expected-wait
  (let [tmp (fs/create-temp-dir)
        obs (str (fs/path tmp "obs"))
        lock (str (fs/path tmp "heavy.lock"))
        hold (fn [ms] (str "{\"name\":\"heavy.hold\",\"ms\":" ms ",\"attributes\":{\"slot\":\"heavy\"}}"))
        _ (fs/create-dirs obs)
        _ (spit (str (fs/path obs "spans.jsonl"))
                (str (hold 600000) "\n" (hold 600000) "\n"
                     "{\"name\":\"heavy.hold\",\"ms\":5,\"attributes\":{\"slot\":\"light\"}}\n"))
        holder (p/process {:out :string :err :string} "bash" "-c" (heavy/wrap "sleep 2" :who "W1" :lock lock :timeout-s 10 :requests (str (fs/path tmp "none")) :meminfo no-room))]
    (with-redefs [heavy/obs-dir (constantly obs)]
      (is (= [600000 600000] (heavy/hold-history)) "screenshot holds do not count")
      (is (wait-for #(fs/exists? (heavy/holder-file lock)) 3000))
      (Thread/sleep 200)
      (let [note (heavy/wait-note lock :heavy)
            r @(p/process {:out :string :err :string} "bash" "-c"
                          (heavy/command "bb test --nothing" :who "W2" :lock lock :timeout-s 0 :requests (str (fs/path tmp "none")) :meminfo no-room))]
        (is (re-find #"held for \d+s, 0 waiting ahead; expected wait about 9m5\ds" note) note)
        (is (= 75 (:exit r)))
        (is (str/includes? (:err r) "expected wait about") "command prints the note while it waits")))
    @holder
    (is (nil? (heavy/wait-note lock :heavy)) "a free slot has no note")))

(deftest one-heavy-command-runs-at-a-time-and-a-waiter-says-who-holds-the-slot
  (let [lock (str (fs/path (fs/create-temp-dir) "heavy.lock"))
        run #(p/process {:out :string :err :string} "bash" "-c" (heavy/wrap %1 :who %2 :lock lock :timeout-s %3 :meminfo no-room))
        holder (run "sleep 1.5; echo held" "W1" 10)]
    (is (wait-for #(fs/exists? (heavy/holder-file lock)) 3000))
    (let [timed-out @(run "echo never" "W2" 0)
          waiter @(run "echo $VARV_HEAVY_SLOT" "W3" 10)]
      (is (= 75 (:exit timed-out)))
      (is (str/includes? (:err timed-out) "gave up after 0 s waiting for the heavy-job slot held by W1: sleep 1.5; echo held"))
      (is (= "" (:out timed-out)))
      (is (str/includes? (:err waiter) "waiting for the heavy-job slot held by W1"))
      (is (= {:exit 0 :out "1\n"} (select-keys waiter [:exit :out])) "it runs after, with the slot marked held")
      (is (= "held\n" (:out @holder))))))

(defn- spans [dir]
  (let [f (fs/path dir "spans.jsonl")]
    (if (fs/exists? f) (mapv #(json/parse-string % true) (str/split-lines (slurp (str f)))) [])))

(deftest the-slot-records-its-waits-and-holds-as-obs-spans
  (let [tmp (fs/create-temp-dir)
        obs (str (fs/path tmp "obs"))
        lock (str (fs/path tmp "heavy.lock"))
        run #(p/process {:out :string :err :string :extra-env {"OBS_DIR" obs}}
                        "bash" "-c" (heavy/wrap %1 :who %2 :lock lock :timeout-s %3 :requests (str (fs/path tmp "none")) :meminfo no-room))]
    (with-redefs [heavy/obs-dir (constantly obs)]
      (let [holder (run "sleep 1; exit 3" "W1" 10)]
        (is (wait-for #(fs/exists? (heavy/holder-file lock)) 3000))
        (let [timed-out @(run "echo never" "W2" 0)
              waiter @(run "echo \"quoted\" 'x'" "W3" 10)]
          (is (= 3 (:exit @holder)) "the wrapper passes the command's exit on")
          (is (= 75 (:exit timed-out)))
          (is (= 0 (:exit waiter)))
          (let [ss (spans obs)
                by (fn [n w] (filter #(and (= n (:name %)) (= w (get-in % [:attributes :who]))) ss))]
            (is (= 4 (count ss)) (pr-str ss))
            (is (= "timeout" (:status (first (by "heavy.wait" "W2")))))
            (is (str/starts-with? (get-in (first (by "heavy.wait" "W2")) [:attributes :holder]) "W1: sleep 1"))
            (is (= "ok" (:status (first (by "heavy.wait" "W3")))))
            (is (>= (:ms (first (by "heavy.wait" "W3"))) 500) "W3 waited for W1's second")
            (is (= {:status "error" :exit 3 :capped false}
                   (let [s (first (by "heavy.hold" "W1"))] {:status (:status s) :exit (get-in s [:attributes :exit]) :capped (get-in s [:attributes :capped])})))
            (is (= "echo \"quoted\" 'x'" (get-in (first (by "heavy.hold" "W3")) [:attributes :cmd])) "quotes survive into JSON")
            (is (re-matches #"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}Z" (:start (first ss))))))))))

(deftest a-slot-holder-asks-the-root-helper-for-its-memory-cap
  (let [tmp (fs/create-temp-dir)
        req (fs/create-dirs (fs/path tmp "req"))
        lock (str (fs/path tmp "heavy.lock"))
        r @(p/process {:out :string :err :string :extra-env {"OBS_DIR" (str (fs/path tmp "obs"))}}
                      "bash" "-c" (heavy/wrap "echo ran" :who "W1" :lock lock :requests (str req)))]
    (is (= "ran\n" (:out r)))
    (is (= 1 (count (fs/glob req "heavy-*"))) "the request names the wrapper's pid")
    ;; bb test runs in the slot, so in a /heavy/ cgroup already: the
    ;; wrapper's child starts capped and has nothing to report.
    (if (str/includes? (slurp "/proc/self/cgroup") "0::/heavy/")
      (is (not (str/includes? (:err r) "without its memory cap")) "already capped, so it says nothing")
      (is (str/includes? (:err r) "without its memory cap") "no helper moved it, so it says so and runs"))))

(deftest a-command-already-in-the-slot-does-not-wait-for-its-parent
  (with-redefs [heavy/held? (constantly false) heavy/wait-note (constantly nil)]
    (is (str/includes? (heavy/command "bb test") "flock"))
    (is (= "make lint" (heavy/command "make lint"))))
  (with-redefs [heavy/held? (constantly true)]
    (is (= "bb test" (heavy/command "bb test")))))
