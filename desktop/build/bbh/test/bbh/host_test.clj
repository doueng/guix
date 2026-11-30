(ns bbh.host-test
  "The headless session host (T258) runs a real bbh acp on a scripted model:
  mail wakes it, it answers, end stops it."
  (:require [babashka.fs :as fs]
            [bbh.hermetic :as hermetic]
            [bbh.inbox :as inbox]
            [bbh.conversation :as conversation]
            [bbh.super.client :as client]
            [bbh.super.host :as host]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :once hermetic/own-fixture)

(def ^:private bbh-bin
  (str (fs/path (fs/parent (fs/parent (fs/parent (fs/parent (fs/parent (fs/absolutize *file*)))))) "bin" "bbh")))

(defn- eventually [ms pred]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [] (or (pred) (when (< (System/currentTimeMillis) end) (Thread/sleep 50) (recur))))))

(deftest mail-wakes-a-hosted-session-and-end-stops-it
  (let [sd (client/super-dir)
        dir (str (fs/create-temp-dir {:prefix "bbh-host-ws"}))
        script (str (fs/path dir "script.edn"))
        init (str (fs/path dir "init.clj"))
        conv "super-W1"
        stop (host/start! sd)]
    (spit script (pr-str ["Took the mail."]))
    (spit init "")
    (try
      (is (eventually 10000 #(host/up? sd)) "the host answers")
      (with-redefs [bbh.sysenv/getenv (let [e (merge (bbh.sysenv/getenv) {"BBH_HOST_BBH" bbh-bin})]
                                         (fn ([] e) ([k] (get e k))))]
        (is (= "T1 larch" (host/call! sd :open {:conversation conv :dir dir :title "T1 larch"
                                                 :env {"BBH_MODEL" (str "script/" script) "BBH_INIT" init}}))))
      (is (eventually 60000 #(:sid (first (host/call! sd :list {})))) "the session started")
      (inbox/send! (conversation/dir conv) "look at the larch")
      (let [messages (fs/path (conversation/dir conv) "messages.jsonl")]
        (is (eventually 60000 #(and (fs/exists? messages) (str/includes? (slurp (str messages)) "Took the mail.")))
            "[mail] woke it and it answered")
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

(deftest the-controller-runs-its-router-in-the-host-without-emacs
  (let [sd (client/super-dir)
        script (str (fs/path (fs/create-temp-dir {:prefix "bbh-host-router"}) "script.edn"))
        init (str (fs/path (fs/parent script) "init.clj"))
        _ (spit script (pr-str ["Router here."]))
        _ (spit init "")
        e (merge (bbh.sysenv/getenv) {"BBH_HOST" "headless" "BBH_HOST_BBH" bbh-bin
                                      "BBH_MODEL" (str "script/" script) "BBH_INIT" init})]
    (with-redefs [bbh.sysenv/getenv (fn ([] e) ([k] (get e k)))]
      (let [stop-host (host/start! sd)
            c ((requiring-resolve 'bbh.super/start!)
               {:dir sd :conversations (conversation/base) :scan-ms 50 :health-ms 200 :manage-router true
                :launch {:workspace! (fn [_ w] (str (fs/create-temp-dir {:prefix "bbh-host-ws"})))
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
            ((requiring-resolve 'bbh.super/stop!) c)
            (stop-host)
            (doseq [s (vals @host/sessions)] (some-> (:proc s) :proc .destroyForcibly))
            (reset! host/sessions {})))))))

(deftest sessions-from-before-the-switch-end-in-emacs-and-a-moved-one-runs-once
  (let [sd (client/super-dir)
        dir (str (fs/create-temp-dir {:prefix "bbh-host-switch"}))
        script (str (fs/path dir "script.edn"))
        init (str (fs/path dir "init.clj"))
        calls (atom [])
        e (merge (bbh.sysenv/getenv) {"BBH_HOST" "headless" "BBH_HOST_BBH" bbh-bin
                                      "BBH_MODEL" (str "script/" script) "BBH_INIT" init})
        stop (host/start! sd)]
    (spit script (pr-str ["Moved."]))
    (spit init "")
    (try
      ;; The bbh-super daemon still runs the sessions it had when bbh-host started.
      (with-redefs [bbh.sysenv/getenv (fn ([] e) ([k] (get e k)))
                    bbh.super.emacs/alive? (constantly true)
                    bbh.super.emacs/call! (fn [f & args]
                                            (swap! calls conj (into [f] args))
                                            (if (= "eng/bbh-super-sweep" f) "(1 0 2 0)" "\"T9 old\""))]
        (is (eventually 10000 #(host/use?)) "the host is in use")
        (testing "a session the host opens is first ended in Emacs, so it never runs twice"
          (is (= "Router" (host/open-here! {:conversation "router" :dir dir :title "Router" :env {}})))
          (is (= ["eng/bbh-super-end" "router"] (first @calls))))
        (testing "a Worker the host never ran ends, and is released, in Emacs"
          (reset! calls [])
          (is (= "T9 old" ((requiring-resolve 'bbh.super/end-session!) {:conversation "super-W9"})))
          (is (= "T9 old" ((requiring-resolve 'bbh.super/release!) {:conversation "super-W9" :dir dir})))
          (is (= ["eng/bbh-super-end" "eng/bbh-super-release"] (map first @calls))))
        (testing "a sweep counts the host's and the daemon's"
          (is (= {:shells-ended 1 :timers-swept 0 :mail-timers 3 :buffers-dropped 0}
                 ((requiring-resolve 'bbh.super/sweep-emacs!) ["super-W9"])))))
      (finally
        (stop)
        (doseq [s (vals @host/sessions)] (some-> (:proc s) :proc .destroyForcibly))
        (reset! host/sessions {})))))
