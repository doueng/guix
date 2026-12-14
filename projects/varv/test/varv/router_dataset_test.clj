(ns varv.router-dataset-test
  "eval/colab/router/dataset.bb (T445): the Router's past decisions as rows."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [varv.hermetic :as hermetic]))

(defn- call [code]
  {:role "assistant" :content ""
   :tool_calls [{:id "t" :type "function"
                 :function {:name "clojure" :arguments (json/generate-string {:code code})}}]})

(defn- mail [o src text] {:role "user" :content (str "[Mail 0-" o "] " o " [" src "] " text)})

(defn- fixture-state
  "A state dir with a Router transcript of five messages and the super.db
  events around them."
  []
  (let [dir (str (fs/create-temp-dir {:prefix "router-dataset"}))
        conv (fs/path dir "conversations" "router")
        db (str (fs/path dir "super" "super.db"))]
    (fs/create-dirs conv)
    (fs/create-dirs (fs/parent db))
    (spit (str (fs/path conv "messages.jsonl"))
          (str/join "\n" (map json/generate-string
                               [(mail "o1" "phone" "Build a thing for alice@example.com")
                                (call "(super-thread! \"Thing\")")
                                (mail "o2" "popup" "About T1: also add colors")
                                (call "(super-start! \"T1\" \"colors\")")
                                (mail "o3" "tern" "what is running?")
                                (call "(super-threads)")
                                (mail "o4" "phone" "tell it to hurry")
                                (call "(super-steer! \"W9\" \"hurry\")")
                                (mail "o5" "phone" "Something else entirely")
                                (call "(super-thread! \"Other\")")])))
    (let [ev (fn [s kind thread data] (format "insert into events values (%d, '2026-12-01T10:%02d:00Z', '%s', %s, '%s', 1);"
                                              s s kind (if thread (str "'" thread "'") "NULL") data))]
      (p/shell {:in (str "create table events (seq integer primary key, at text, kind text, thread text, data text, v integer);"
                         "create table workers (id text primary key, thread text, state text, data text);"
                         "insert into workers values ('W9', 'T1', 'working', '{}');"
                         (ev 1 "router-queued" nil "{:outbox \"o1\"}")
                         (ev 2 "thread-created" "T1" "{:id \"T1\", :title \"Thing\"}")
                         (ev 3 "router-queued" nil "{:outbox \"o2\"}")
                         (ev 4 "worker-started" "T1" "{}")
                         (ev 5 "router-queued" nil "{:outbox \"o3\"}")
                         (ev 7 "router-queued" nil "{:outbox \"o4\"}")
                         (ev 9 "router-queued" nil "{:outbox \"o5\"}")
                         (ev 10 "thread-created" "T2" "{:id \"T2\", :title \"Other\"}"))}
               "sqlite3" db))
    dir))

(deftest each-message-becomes-a-row-labelled-with-what-the-router-did
  (let [state (fixture-state)
        out (str (fs/path state "rows.jsonl"))
        _ (p/shell {:out :string} "snabb" (str (fs/path hermetic/varv-dir "eval" "colab" "router" "dataset.bb"))
                   out "--state" state)
        rows (mapv #(json/parse-string % true) (str/split-lines (slurp out)))
        by (into {} (map (juxt :outbox identity) rows))]
    (is (= ["new" "T1" "none" "T1" "new"] (mapv :label rows))
        "super-thread! is new, super-start! or a steer of its Worker is that thread, anything else none")
    (is (= ["train" "train" "train" "train" "test"] (mapv :split rows)) "the last fifth by time is held out")
    (is (some #{"T1"} (:options (by "o2"))) "a thread that existed is a candidate")
    (is (not (some #{"T1"} (:options (by "o1")))) "a thread created after the message is not")
    (is (str/includes? (:prompt (by "o2")) "T1 [idle") "candidates carry their state")
    (is (str/includes? (:prompt (by "o3")) "T1 [working") "a started Worker shows as working")
    (is (str/includes? (:prompt (by "o2")) "-> new T1") "history names the thread a new decision created")
    (is (str/includes? (:prompt (by "o1")) "<email>"))
    (is (not (str/includes? (slurp out) "alice@example.com")) "emails never leave the laptop")))
