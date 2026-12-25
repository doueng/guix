(ns varv.host-test
  "The headless session host (T258) runs a real varv acp on a scripted model:
  mail wakes it, it answers, end stops it."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [varv.hermetic :as hermetic]
            [varv.props :as props]
            [varv.inbox :as inbox]
            [varv.conversation :as conversation]
            [varv.super.client :as client]
            [varv.super.host :as host]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(use-fixtures :once hermetic/own-fixture)

(def ^:private varv-bin
  (str (fs/path hermetic/bin-dir "varv")))

(defn- eventually [ms pred]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [] (or (pred) (when (< (System/currentTimeMillis) end) (Thread/sleep 50) (recur))))))

(deftest mail-wakes-a-hosted-session-and-end-stops-it
  (let [sd (client/super-dir)
        dir (str (fs/create-temp-dir {:prefix "varv-host-ws"}))
        script (str (fs/path dir "script.edn"))
        init (str (fs/path dir "init.clj"))
        conv "super-W1"
        stop (host/start! sd)]
    (spit script (pr-str ["Took the mail."]))
    (spit init "")
    (try
      (is (eventually 10000 #(host/up? sd)) "the host answers")
      (with-redefs [varv.sysenv/getenv (let [e (merge (varv.sysenv/getenv) {"VARV_HOST_VARV" varv-bin})]
                                         (fn ([] e) ([k] (get e k))))]
        (is (= "T1 larch" (host/call! sd :open {:conversation conv :dir dir :title "T1 larch"
                                                 :env {"VARV_MODEL" (str "script/" script) "VARV_INIT" init}}))))
      (is (eventually 60000 #(:sid (first (host/call! sd :list {})))) "the session started")
      (inbox/send! (conversation/dir conv) "look at the larch")
      (host/poke! sd)
      (let [messages (fs/path (conversation/dir conv) "messages.jsonl")]
        ;; Sooner than the host's own look every mail-ms: the poke woke it.
        (is (< 20000 host/mail-ms))
        (is (eventually 20000 #(and (fs/exists? messages) (str/includes? (slurp (str messages)) "Took the mail.")))
            "[mail] woke it at the poke and it answered")
        (is (eventually 10000 #(empty? (inbox/pending (conversation/dir conv)))) "it took the mail"))
      (testing "release marks it finished, so mail no longer wakes it"
        (is (= "T1 larch" (host/call! sd :release {:conversation conv :dir dir})))
        (is (:finished (first (host/call! sd :list {})))))
      (testing "end stops its process group"
        (is (= "T1 larch" (host/call! sd :end {:conversation conv})))
        (is (eventually 10000 #(not (:alive (first (host/call! sd :list {})))))))
      (testing "sweep reports what it ended, watched and dropped"
        (is (= [0 0 0 0] (host/call! sd :sweep {:ended [conv]}))))
      (testing "an unknown op is an error, not a crash"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unknown-op" (host/call! sd :nope {}))))
      (finally
        (stop)
        (doseq [s (vals @host/sessions)] (some-> (:proc s) :proc .destroyForcibly))
        (reset! host/sessions {})))))

(deftest a-replaced-host-leaves-its-successor-reachable
  (let [sd (client/super-dir)
        stop-old (host/start! sd)
        stop-new (host/start! sd)]
    (try
      (stop-old)
      (is (host/up? sd) "the old host's exit keeps the new host's entry")
      (finally (stop-new)))
    (is (not (host/up? sd)) "the last host's exit removes its entry")))

(defn- path-of
  "The PATH process PID started with, nil while the kernel is still loading its
  program, when environ reads as empty."
  [pid]
  (try (some #(second (re-matches #"(?s)PATH=(.*)" %)) (str/split (slurp (str "/proc/" pid "/environ")) #"\x00"))
       (catch java.io.IOException _ nil)))

(deftest a-hosted-session-gets-the-login-path-and-a-failed-turn-is-logged
  ;; The varv-host service runs the host with only the Guix profiles on PATH.
  ;; claude, wf and the other launchers live in ~/.local/bin, which the
  ;; login profile adds, so a session started with the host's PATH failed
  ;; every turn, and the host dropped the error.
  (let [home (varv.sysenv/getenv "HOME")
        local-bin (str (fs/path home ".local" "bin"))
        narrow (str/join ":" (distinct (map #(str (fs/parent %)) [(fs/which "snabb") (fs/which "bash")])))
        dir (str (fs/create-temp-dir {:prefix "varv-host-path"}))
        init (str (fs/path dir "init.clj"))
        conv "super-W2"
        err (java.io.StringWriter.)
        e (merge (varv.sysenv/getenv) {"PATH" narrow "VARV_HOST_VARV" varv-bin "VARV_INIT" init
                                       "VARV_MODEL" "claude/claude-opus-5-5"
                                       "VARV_CLAUDE" (str (fs/path dir "no-such-claude"))})]
    (spit init "")
    (fs/create-dirs local-bin)
    (spit (str (fs/path home ".bash_profile")) "export PATH=\"$HOME/.local/bin:$PATH\"\n")
    (try
      (with-redefs [varv.sysenv/getenv (fn ([] e) ([k] (get e k)))]
        (host/open! {:conversation conv :dir dir :title "T2 alder" :env {}})
        (testing "the session's PATH is the login shell's, not the host's"
          ;; /proc shows no environment, or the host's, until the spawned process has run exec.
          (let [pid (.pid (:proc (:proc (get @host/sessions conv))))]
            (is (eventually 60000 #(= local-bin (some-> (path-of pid) (str/split #":") first))) (path-of pid))))
        (is (eventually 60000 #(:sid (get @host/sessions conv))) "the session started")
        (inbox/send! (conversation/dir conv) "look at the alder")
        (testing "a turn that fails reaches the host's log"
          (binding [*err* err]
            (is (eventually 60000 #(do (host/wake!) (str/includes? (str err) "turn failed"))) (str err)))
          (is (str/includes? (str err) (str "varv host: " conv " turn failed")))
          (is (str/includes? (str err) "no-such-claude"))))
      (finally
        (doseq [s (vals @host/sessions)] (some-> (:proc s) :proc .destroyForcibly))
        (reset! host/sessions {})))))

(def ^:private holds
  "What each kind of work under way changes in a host that has none."
  {:worker-between-turns #(assoc-in % [:worker :finished] false)
   :worker-in-its-last-turn #(assoc-in % [:worker :busy] true)
   :router-in-a-mail-turn #(assoc-in % [:router :busy] true)
   :router-in-a-typed-turn #(assoc-in % [:agent :busy] true)
   :router-has-mail #(update % :mail conj nil)
   :router-just-typed-in #(assoc-in % [:agent :age] (:recent %))
   :router-starting #(assoc % :agent nil)})

(def ^:private gen-host
  (gen/let [n (gen/frequency [[1 (gen/return 0)] [3 (gen/return 1)] [1 (gen/choose 2 4)]])
            under-way (gen/vector (gen/elements (keys holds)) n)
            recent (gen/elements [0 1 59999 60000])
            age (gen/elements [nil 60001 86400000])
            cancels (gen/choose 0 2)
            dead (gen/vector (gen/hash-map :router? gen/boolean :finished gen/boolean :busy gen/boolean) 0 2)]
    {:under-way (set under-way) :recent recent :age age :cancels cancels :dead dead}))

(deftest property-a-host-is-idle-exactly-when-no-work-is-under-way
  (let [live (p/process ["sleep" "3600"])
        dead (p/process ["true"])
        _ @dead
        router (conversation/dir "router")
        now 1800000000000
        session (fn [proc conv {:keys [finished busy]}] {:conversation conv :proc proc :finished finished :busy (atom (boolean busy))})
        idle-with? (fn [{:keys [under-way recent age cancels] dead-ones :dead}]
                     (let [h (reduce (fn [h k] ((holds k) h))
                                     {:worker {:finished true} :router {} :agent {:age age} :recent recent
                                      :mail (vec (repeat cancels "cancel"))}
                                     under-way)]
                       (fs/delete-tree router)
                       (fs/create-dirs router)
                       (doseq [kind (:mail h)] (inbox/send! router "m" nil {:kind kind}))
                       (when-let [{:keys [age busy]} (:agent h)]
                         (inbox/announce! {:root router :project "/r" :prompted-at (when age (- now age))} (boolean busy)))
                       (reset! host/sessions
                               (into {"super-W1" (session live "super-W1" (:worker h)) "router" (session live "router" (:router h))}
                                     (map-indexed (fn [i d] [(str "dead-" i) (session dead (if (:router? d) "router" (str "super-W" (+ 2 i))) d)]))
                                     dead-ones))
                       (host/idle? now)))]
    (try
      (props/check "host-idle" 200
                   (prop/for-all [c gen-host]
                     (let [k (:under-way c)]
                       (props/reached! (if (= 1 (count k)) (first k) :several) (seq k))
                       (props/reached! :none-with-a-dead-busy-session (and (empty? k) (some :busy (:dead c))))
                       (props/reached! :none-with-a-cancel-waiting (and (empty? k) (pos? (:cancels c))))
                       (= (empty? k) (idle-with? c))))
                   :fast 200
                   :reach (into #{:several :none-with-a-dead-busy-session :none-with-a-cancel-waiting} (keys holds)))
      (finally
        (reset! host/sessions {})
        (p/destroy-tree live)
        (fs/delete-tree router)))))

(deftest a-host-on-an-old-runtime-outlasts-its-workers-only
  ;; A real host process whose snabb moves under it, as a new Home generation
  ;; moves it: a Worker between turns keeps it, an idle Router does not.
  (let [tmp (fs/create-temp-dir {:prefix "varv-host-follow"})
        data (str (fs/path tmp "data"))
        sd (str (fs/path data "varv" "super"))
        bin (fs/create-dirs (fs/path tmp "bin"))
        snabb (str (fs/real-path (fs/which "snabb")))
        next-snabb (fs/path tmp "next-snabb")
        script (str (fs/path tmp "script.edn"))
        init (str (fs/path tmp "init.clj"))
        _ (do (spit script (pr-str ["Unused."])) (spit init "") (fs/create-dirs sd)
              (spit (str next-snabb) (str "#!/usr/bin/env bash\nexec " snabb " \"$@\"\n"))
              (fs/set-posix-file-permissions next-snabb "rwxr-xr-x")
              (fs/create-sym-link (fs/path bin "snabb") snabb))
        proc (p/process {:out (str (fs/path tmp "log")) :err :out
                         :env (merge (into {} (varv.sysenv/getenv))
                                     {"PATH" (str bin ":" (varv.sysenv/getenv "PATH")) "XDG_DATA_HOME" data
                                      "VARV_SUPER_FOLLOW_MS" "100" "VARV_HOST_VARV" varv-bin
                                      "VARV_MODEL" (str "script/" script) "VARV_INIT" init})}
                        varv-bin "super" "host")
        log #(slurp (str (fs/path tmp "log")))
        open #(host/call! sd :open {:conversation % :dir (str tmp) :title % :env {}})]
    (try
      (is (eventually 30000 #(host/up? sd)) "the host answers")
      (run! open ["router" "super-W3"])
      (is (eventually 60000 #(every? :sid (host/call! sd :list {}))) "both sessions started")
      (fs/delete (fs/path bin "snabb"))
      (fs/create-sym-link (fs/path bin "snabb") next-snabb)
      (is (not (eventually 5000 #(not (p/alive? proc)))) (str "a Worker that has not ended keeps the host: " (log)))
      (is (= "super-W3" (host/call! sd :end {:conversation "super-W3"})))
      (is (eventually 30000 #(not (p/alive? proc))) (str "with the Router alone, and idle, it exits: " (log)))
      (is (= 0 (:exit (deref proc 1000 nil))))
      (finally
        (p/destroy-tree proc)
        (fs/delete-tree tmp)))))

(deftest the-controller-runs-its-router-in-the-host
  (let [sd (client/super-dir)
        script (str (fs/path (fs/create-temp-dir {:prefix "varv-host-router"}) "script.edn"))
        init (str (fs/path (fs/parent script) "init.clj"))
        _ (spit script (pr-str ["Router here."]))
        _ (spit init "")
        e (merge (varv.sysenv/getenv) {"VARV_HOST_VARV" varv-bin
                                       "VARV_MODEL" (str "script/" script) "VARV_INIT" init})]
    (with-redefs [varv.sysenv/getenv (fn ([] e) ([k] (get e k)))]
      (let [stop-host (host/start! sd)
            c ((requiring-resolve 'varv.super/start!)
               {:dir sd :conversations (conversation/base) :scan-ms 50 :health-ms 200 :manage-router true
                :launch {:workspace! (fn [_ w] (str (fs/create-temp-dir {:prefix "varv-host-ws"})))
                         :land! (fn [_] {:landed nil}) :retire! (constantly nil)}})]
        (try
          (is (eventually 60000 #(some (fn [s] (and (= "router" (:conversation s)) (:sid s))) (host/call! sd :list {})))
              "the controller opened its Router in the host")
          (is (eventually 60000 #(inbox/agent (conversation/root (conversation/dir "router")))) "the Router announced itself")
          (is (= :router (:to (:ok (client/call! sd {:command :say! :args {:text "hello from tern" :origin :tern}})))))
          (let [messages (fs/path (conversation/dir "router") "messages.jsonl")]
            (is (eventually 60000 #(and (fs/exists? messages) (str/includes? (slurp (str messages)) "Router here.")))
                "the mail reached the hosted Router, which answered")
            (is (str/includes? (slurp (str messages)) "[tern] hello from tern") "the Router saw where it came from"))
          (finally
            ((requiring-resolve 'varv.super/stop!) c)
            (stop-host)
            (doseq [s (vals @host/sessions)] (some-> (:proc s) :proc .destroyForcibly))
            (reset! host/sessions {})))))))
