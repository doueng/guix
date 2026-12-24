(ns varv.host-test
  "The headless session host (T258) runs a real varv acp on a scripted model:
  mail wakes it, it answers, end stops it."
  (:require [babashka.fs :as fs]
            [varv.hermetic :as hermetic]
            [varv.inbox :as inbox]
            [varv.conversation :as conversation]
            [varv.super.client :as client]
            [varv.super.host :as host]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]))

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
  (some #(second (re-matches #"(?s)PATH=(.*)" %)) (str/split (slurp (str "/proc/" pid "/environ")) #"\x00")))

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
