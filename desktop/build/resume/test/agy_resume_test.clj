(ns agy-resume-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [agy-resume]))

(def env {"OSC7577_TOKEN" "abcdefghijklmnopqrstuvwxyz"})

(deftest a-conversation-becomes-a-resume-command
  (is (= {:argv ["agy" "--conversation" "7b7111d1-5fdb-4983-b7dd-d13dcff0217c"] :cwd "/home/engstrand/guix"}
         (agy-resume/report-for {"conversationId" "7b7111d1-5fdb-4983-b7dd-d13dcff0217c"
                                 "cwd" "/home/engstrand/guix" "hookEventName" "PreInvocation"})))
  (testing "no id, or one that is not an id, reports nothing; a relative cwd is left out"
    (is (nil? (agy-resume/report-for {"cwd" "/tmp"})))
    (is (nil? (agy-resume/report-for {"conversationId" "a b"})))
    (is (nil? (agy-resume/report-for {"conversationId" "--help\n"})))
    (is (= {:argv ["agy" "--conversation" "c1"]} (agy-resume/report-for {"conversationId" "c1" "cwd" "rel"})))))

(deftest each-pane-hears-a-conversation-once
  (let [d (fs/create-temp-dir)
        tty (str (fs/create-temp-file))
        opts {:env env :tty tty :dir (str d "/m")}
        report! #(agy-resume/report-once! {"conversationId" % "cwd" "/tmp"} opts)]
    (is (str/starts-with? (report! "c1") "\u001b]7577;"))
    (is (nil? (report! "c1")) "the same conversation again is not re-reported")
    (is (some? (report! "c2")) "switching conversation (/resume) reports the new one")
    (is (some? (agy-resume/report-once! {"conversationId" "c2"} (assoc opts :env {"OSC7577_TOKEN" "zyxwvutsrqponmlkjihgfedcba"})))
        "another pane (token) hears it too")
    (is (str/includes? (slurp tty) "YzI=") "the terminal got the last report (c2)")
    (is (nil? (agy-resume/report-once! {"conversationId" "c3"} (assoc opts :env {}))) "outside Kaj there is no token")
    (fs/delete-tree d)))
